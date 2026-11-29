package top.mcocet.hlbot.nav.neural;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Offline trainer for the bundled driving network. Run from the repository root after changing the expert
 * policy or the observation layout:
 *
 * <pre>
 *   javac -encoding UTF-8 -d build/neural src/main/java/top/mcocet/hlbot/nav/neural/*.java
 *   java -cp build/neural top.mcocet.hlbot.nav.neural.NavPilotTrainer
 * </pre>
 *
 * <p>Writes {@code src/main/resources/models/pilot.net}, then reloads it and prints example decisions.
 * {@code verify} loads the model through the same classpath resource the navigator uses;
 * {@code train <journal> <output>} retrains from the T/E lines of a live experience log, which is what
 * {@code goto neural train} calls on a worker thread.
 *
 * <p>The expert clones the rule follower's key decisions AND two things the plain follower cannot do:
 * it reads the far-field sector statistics to detour around a wall band before touching it, and it reads
 * the frame-stack memory to stop repeating a direction that already failed (the concave-trap escape).
 * The synthetic generator builds matching scenarios - including U-shaped traps with a stuck history - so
 * both behaviours have training samples, not just the flat-ground case.
 */
public final class NavPilotTrainer {
   private static final Random RANDOM = new Random(20261129L);
   private static final String[] LABELS = NavPilot.labels();
   /** Two hidden layers sized for the 396-feature observation (rays + far field + memory). */
   private static final int[] HIDDEN = {192, 96};
   /** Minimum live ticks before a retrain is worth running. */
   private static final int MIN_TICKS = 2000;
   private static final int RAY_LEN = NavPilot.RAY_DEGREES.length * NavPilot.RAY_DISTANCES.length * NavPilot.RAY_VALUES;
   private static final int FAR_LEN = NavPilot.FAR_SECTORS * NavPilot.FAR_RINGS * NavPilot.FAR_VALUES;
   private static final int MEM_LEN = NavPilot.MEMORY_TICKS * NavPilot.MEMORY_VALUES;

   /** What a training run from live experience produced. */
   public record TrainReport(int trips, int samples, double trainAccuracy, double devAccuracy) {
   }

   private NavPilotTrainer() {
   }

   public static void main(final String[] args) throws Exception {
      if (args.length > 0 && "verify".equals(args[0])) {
         verify();
         return;
      }

      if (args.length >= 3 && "train".equals(args[0])) {
         TrainReport report = trainFromExperience(Path.of(args[1]), Path.of(args[2]));
         System.out.printf(Locale.ROOT, "[pilot-train] trips=%d samples=%d train acc=%.3f dev acc=%.3f -> %s%n",
            report.trips(), report.samples(), report.trainAccuracy(), report.devAccuracy(), args[2]);
         return;
      }

      Path output = Path.of(args.length > 0 ? args[0] : "src/main/resources/models");
      Files.createDirectories(output);
      train(output.resolve("pilot.net"));
   }

   // ==================== the expert ====================

   /**
    * The key decision for this observation. Order: arrival, water, climbing, alignment, then the near
    * facts - with a far-field detour and a memory-based escape woven in where the plain follower is blind.
    */
   static NavPilot.Action expert(final NavPilot.Observation o) {
      if (o.distance() < 0.55) {
         return NavPilot.Action.IDLE;
      }

      if (o.inWater()) {
         return o.vertical() > -0.6 ? NavPilot.Action.SPRINT_JUMP : NavPilot.Action.SPRINT;
      }

      if (o.climbable()) {
         if (o.vertical() > 0.0) {
            return NavPilot.Action.JUMP;
         }
         if (o.vertical() < 0.0) {
            return NavPilot.Action.CLIMB_DOWN;
         }
         return NavPilot.Action.FORWARD;
      }

      double yawError = Math.toDegrees(Math.atan2(o.yawErrorSin(), o.yawErrorCos()));
      if (Math.abs(yawError) > 30.0 && o.distance() > 1.2) {
         return NavPilot.Action.ALIGN;
      }

      boolean feet = ray(o, 0, 0, 1) > 0.5;
      boolean head = ray(o, 0, 0, 2) > 0.5;
      boolean water = ray(o, 0, 0, 3) > 0.5;
      boolean hazard = ray(o, 0, 0, 4) > 0.5;
      double delta = (ray(o, 0, 0, 0) * 2.0 - 1.0) * 3.0;

      if (hazard) {
         return avoid(o);
      }

      if (feet) {
         if (!head) {
            return NavPilot.Action.JUMP;
         }
         return o.digAllowed() ? NavPilot.Action.DIG : avoid(o);
      }

      if (delta < -1.8 && !water) {
         return avoid(o);
      }

      // Far-field detour: the corridor ahead is a wall band but a flank is open - go around it now,
      // instead of walking into it and only then reacting. Sector 2/1 are the right flank, 6/7 the left.
      if (o.distance() > 4.0) {
         double aheadBlocked = far(o, 0, 1, 3) + far(o, 0, 2, 3);
         double rightOpen = far(o, 1, 1, 0) + far(o, 2, 1, 0);
         double leftOpen = far(o, 6, 1, 0) + far(o, 7, 1, 0);
         if (aheadBlocked > 1.2 && Math.max(leftOpen, rightOpen) > 1.0) {
            return leftOpen >= rightOpen ? NavPilot.Action.LEFT : NavPilot.Action.RIGHT;
         }
      }

      if (water) {
         return NavPilot.Action.FORWARD;
      }

      boolean clear2 = ray(o, 0, 1, 1) < 0.5 && ray(o, 0, 1, 4) < 0.5;
      boolean clear3 = ray(o, 0, 2, 1) < 0.5 && ray(o, 0, 2, 4) < 0.5;
      if (o.canSprint() && o.distance() > 2.0 && clear2 && clear3) {
         return NavPilot.Action.SPRINT;
      }

      return NavPilot.Action.FORWARD;
   }

   /**
    * Sidestep toward the more open side; when the recent history shows no progress, prefer a direction
    * that has NOT been tried in the last few ticks - that is the concave-trap escape the memory is for.
    */
   private static NavPilot.Action avoid(final NavPilot.Observation o) {
      double left = blocked(o, 2) + blocked(o, 4);
      double right = blocked(o, 1) + blocked(o, 3);
      // Combine the near rays with the far-field flank openness, so a trap whose exit is only visible
      // at range still escapes toward the open side.
      double leftScore = (2.0 - left) + far(o, 6, 1, 0) + far(o, 7, 1, 0);
      double rightScore = (2.0 - right) + far(o, 1, 1, 0) + far(o, 2, 1, 0);

      NavPilot.Action[] order = leftScore >= rightScore
         ? new NavPilot.Action[]{NavPilot.Action.LEFT, NavPilot.Action.RIGHT, NavPilot.Action.BACK}
         : new NavPilot.Action[]{NavPilot.Action.RIGHT, NavPilot.Action.LEFT, NavPilot.Action.BACK};

      if (recentStuck(o, 4)) {
         for (NavPilot.Action candidate : order) {
            if (!recentlyTried(o, candidate, 4)) {
               return candidate;
            }
         }
         return NavPilot.Action.BACK;
      }

      return order[0];
   }

   /** True when the last {@code ticks} remembered ticks all failed to move (and there IS history). */
   private static boolean recentStuck(final NavPilot.Observation o, final int ticks) {
      boolean any = false;
      for (int t = NavPilot.MEMORY_TICKS - ticks; t < NavPilot.MEMORY_TICKS; t++) {
         if (mem(o, t, 16) < 0.5) {
            // A zero-filled slot (no history yet) is not evidence of being stuck.
            boolean empty = true;
            for (int a = 0; a < 12; a++) {
               if (mem(o, t, a) > 0.5) {
                  empty = false;
                  break;
               }
            }
            if (!empty) {
               any = true;
            }
         } else {
            return false;
         }
      }
      return any;
   }

   private static boolean recentlyTried(final NavPilot.Observation o, final NavPilot.Action action, final int ticks) {
      for (int t = NavPilot.MEMORY_TICKS - ticks; t < NavPilot.MEMORY_TICKS; t++) {
         if (mem(o, t, action.ordinal()) > 0.5) {
            return true;
         }
      }
      return false;
   }

   private static double blocked(final NavPilot.Observation o, final int direction) {
      return ray(o, direction, 0, 1) + ray(o, direction, 0, 4)
         + Math.max(0.0, -((ray(o, direction, 0, 0) * 2.0 - 1.0) * 3.0) - 1.0) * 0.2;
   }

   private static double ray(final NavPilot.Observation o, final int direction, final int distance, final int value) {
      return o.rays()[(direction * NavPilot.RAY_DISTANCES.length + distance) * NavPilot.RAY_VALUES + value];
   }

   private static double far(final NavPilot.Observation o, final int sector, final int ring, final int value) {
      return o.farField()[NavPilot.farIndex(sector, ring, value)];
   }

   private static double mem(final NavPilot.Observation o, final int tick, final int value) {
      return o.memory()[NavPilot.memoryIndex(tick, value)];
   }

   // ==================== synthetic observations ====================

   /**
    * One random observation, scenario first so every expert branch gets samples: flat ground, a step, a
    * wall, water, a ladder, a hole, a hazard edge, a concave trap with a stuck history, and mixed noise.
    * Near rays and far field are generated from the SAME scenario so they agree with each other.
    */
   private static NavPilot.Observation synthetic() {
      double[] rays = new double[RAY_LEN];
      double[] far = new double[FAR_LEN];
      int scenario = RANDOM.nextInt(100);
      boolean inWater = false;
      boolean climbable = false;
      double vertical = (RANDOM.nextDouble() * 2.0 - 1.0) * 2.0;
      boolean trap = false;

      // Baseline: open ground everywhere, then the scenario overwrites what it needs.
      for (int sector = 0; sector < NavPilot.FAR_SECTORS; sector++) {
         for (int ring = 0; ring < NavPilot.FAR_RINGS; ring++) {
            setFar(far, sector, ring, 0.85 + RANDOM.nextDouble() * 0.15, 0.0, 0.0, 0.05, 0.5);
         }
      }

      if (scenario < 24) {
         // Flat open ground, occasionally with scenery far out.
         for (int dir = 0; dir < 5; dir++) {
            for (int dist = 0; dist < 3; dist++) {
               boolean farBlock = dist == 2 && RANDOM.nextDouble() < 0.1;
               setRay(rays, dir, dist, 0.0, farBlock, farBlock, false, false, false);
            }
         }
      } else if (scenario < 36) {
         // A one-block step ahead.
         int width = RANDOM.nextInt(3);
         for (int dir = 0; dir < 5; dir++) {
            for (int dist = 0; dist < 3; dist++) {
               boolean step = dir == 0 && dist <= width;
               setRay(rays, dir, dist, step ? 1.0 : 0.0, step, false, false, false, false);
            }
         }
         setFar(far, 0, 0, 0.4, 0.0, 0.0, 0.5, 0.62);
         vertical = 1.0;
      } else if (scenario < 48) {
         // A wall band ahead, one to three cells deep; the flanks decide the detour.
         int depth = 1 + RANDOM.nextInt(3);
         boolean leftOpen = RANDOM.nextBoolean();
         for (int dir = 0; dir < 5; dir++) {
            for (int dist = 0; dist < 3; dist++) {
               boolean wall = dir == 0 ? dist < depth : RANDOM.nextDouble() < 0.3;
               setRay(rays, dir, dist, 0.0, wall, wall, false, false, false);
            }
         }
         for (int ring = 0; ring < 3; ring++) {
            setFar(far, 0, ring, 0.1, 0.0, 0.0, 0.9, 0.5);
         }
         setFar(far, leftOpen ? 6 : 2, 1, 0.9, 0.0, 0.0, 0.05, 0.5);
         setFar(far, leftOpen ? 7 : 1, 1, 0.85, 0.0, 0.0, 0.1, 0.5);
         setFar(far, leftOpen ? 2 : 6, 1, 0.2, 0.0, 0.0, 0.7, 0.5);
      } else if (scenario < 58) {
         // Water ahead and usually around the body too.
         inWater = RANDOM.nextDouble() < 0.7;
         vertical = -1.0 + RANDOM.nextDouble() * 2.0;
         for (int dir = 0; dir < 5; dir++) {
            for (int dist = 0; dist < 3; dist++) {
               boolean wet = dir == 0 || RANDOM.nextDouble() < 0.6;
               setRay(rays, dir, dist, wet ? -0.5 : 0.0, false, false, wet, false, false);
            }
         }
         for (int sector = 0; sector < NavPilot.FAR_SECTORS; sector++) {
            setFar(far, sector, 1, 0.3, 0.6, 0.0, 0.1, 0.44);
         }
      } else if (scenario < 65) {
         // A ladder column.
         climbable = true;
         vertical = (RANDOM.nextBoolean() ? 1.0 : -1.0) * (1.0 + RANDOM.nextDouble() * 3.0);
         for (int dir = 0; dir < 5; dir++) {
            for (int dist = 0; dist < 3; dist++) {
               setRay(rays, dir, dist, 0.0, dir == 0, false, false, false, dir == 0);
            }
         }
      } else if (scenario < 72) {
         // A deep hole right ahead, dry or with water at the bottom.
         boolean wet = RANDOM.nextDouble() < 0.3;
         for (int dir = 0; dir < 5; dir++) {
            for (int dist = 0; dist < 3; dist++) {
               boolean hole = dir == 0 && dist == 0;
               setRay(rays, dir, dist, hole ? -3.0 : 0.0, false, false, hole && wet, false, false);
            }
         }
         setFar(far, 0, 0, 0.1, wet ? 0.5 : 0.0, 0.0, 0.1, 0.15);
      } else if (scenario < 78) {
         // A hazard edge: lava/fire ahead, the sides decide the escape.
         for (int dir = 0; dir < 5; dir++) {
            for (int dist = 0; dist < 3; dist++) {
               boolean hot = dir == 0 ? dist == 0 : RANDOM.nextDouble() < 0.25;
               setRay(rays, dir, dist, 0.0, false, false, false, hot, false);
            }
         }
         setFar(far, 0, 0, 0.3, 0.0, 0.6, 0.2, 0.5);
      } else if (scenario < 90) {
         // A concave trap: ahead AND both diagonals are walls, only the wide flanks are open. The body
         // has been pressing forward without moving - the memory must drive the escape sideways.
         trap = true;
         for (int dir = 0; dir < 5; dir++) {
            for (int dist = 0; dist < 3; dist++) {
               boolean wall = dir <= 2 || RANDOM.nextDouble() < 0.5;
               setRay(rays, dir, dist, 0.0, wall, wall, false, false, false);
            }
         }
         for (int ring = 0; ring < 3; ring++) {
            setFar(far, 0, ring, 0.05, 0.0, 0.0, 0.95, 0.5);
            setFar(far, 1, ring, 0.1, 0.0, 0.0, 0.85, 0.5);
            setFar(far, 7, ring, 0.1, 0.0, 0.0, 0.85, 0.5);
         }
         boolean leftOpen = RANDOM.nextBoolean();
         setFar(far, leftOpen ? 6 : 2, 1, 0.9, 0.0, 0.0, 0.05, 0.5);
         setFar(far, leftOpen ? 2 : 6, 1, 0.15, 0.0, 0.0, 0.8, 0.5);
      } else {
         // Mixed noise.
         for (int dir = 0; dir < 5; dir++) {
            for (int dist = 0; dist < 3; dist++) {
               boolean solid = RANDOM.nextDouble() < 0.3;
               setRay(rays, dir, dist, (RANDOM.nextDouble() * 2.0 - 1.0) * 2.0, solid,
                  solid && RANDOM.nextDouble() < 0.5, RANDOM.nextDouble() < 0.15,
                  RANDOM.nextDouble() < 0.08, RANDOM.nextDouble() < 0.08);
            }
         }
         for (int sector = 0; sector < NavPilot.FAR_SECTORS; sector++) {
            for (int ring = 0; ring < NavPilot.FAR_RINGS; ring++) {
               setFar(far, sector, ring, RANDOM.nextDouble(), RANDOM.nextDouble() * 0.4,
                  RANDOM.nextDouble() * 0.2, RANDOM.nextDouble() * 0.6, RANDOM.nextDouble());
            }
         }
      }

      // A small shake so the same scenario never produces the exact same vector twice.
      for (int i = 0; i < rays.length; i++) {
         if (RANDOM.nextDouble() < 0.05) {
            rays[i] = clamp01(rays[i] + (RANDOM.nextDouble() - 0.5) * 0.2);
         }
      }

      double distance = RANDOM.nextDouble() < 0.06 ? RANDOM.nextDouble() * 0.5 : 0.6 + RANDOM.nextDouble() * 23.0;
      double yawError = RANDOM.nextDouble() < 0.7
         ? (RANDOM.nextDouble() * 2.0 - 1.0) * 25.0
         : (RANDOM.nextDouble() * 2.0 - 1.0) * 180.0;
      double radians = Math.toRadians(yawError);

      double[] memory = memory(trap, distance, radians);
      // Half the traps forbid digging, so the memory-based sideways escape (not DIG) is what the expert
      // demonstrates there - otherwise the escape branch would barely get any samples.
      boolean digAllowed = trap && RANDOM.nextBoolean() ? false : RANDOM.nextDouble() < 0.75;

      return new NavPilot.Observation(
         Math.sin(radians), Math.cos(radians), distance, vertical,
         !inWater && RANDOM.nextDouble() < 0.9, inWater, climbable,
         RANDOM.nextDouble() * 0.5, RANDOM.nextDouble() < 0.7, digAllowed,
         rays, far, memory
      );
   }

   /**
    * A plausible recent history: empty for a fresh trip, a stuck run of failed forward/jump attempts for
    * a trap, or ordinary moving ticks otherwise. Values use the runtime normalisation exactly.
    */
   private static double[] memory(final boolean trap, final double distance, final double yawRadians) {
      double[] memory = new double[MEM_LEN];
      int fill = RANDOM.nextInt(100);
      if (fill < 20) {
         return memory; // fresh trip: no history yet
      }

      int ticks = trap ? 4 + RANDOM.nextInt(4) : 2 + RANDOM.nextInt(NavPilot.MEMORY_TICKS - 2);
      NavPilot.Action[] stuckActions = {NavPilot.Action.FORWARD, NavPilot.Action.JUMP, NavPilot.Action.SPRINT};
      NavPilot.Action[] movingActions = {NavPilot.Action.FORWARD, NavPilot.Action.SPRINT, NavPilot.Action.JUMP,
         NavPilot.Action.LEFT, NavPilot.Action.RIGHT, NavPilot.Action.ALIGN};

      for (int t = NavPilot.MEMORY_TICKS - ticks; t < NavPilot.MEMORY_TICKS; t++) {
         NavPilot.Action action = trap
            ? stuckActions[RANDOM.nextInt(stuckActions.length)]
            : movingActions[RANDOM.nextInt(movingActions.length)];
         boolean moved = !trap && RANDOM.nextDouble() < 0.85;
         int base = NavPilot.memoryIndex(t, 0);
         memory[base + action.ordinal()] = 1.0;
         memory[base + 12] = Math.min(1.0, distance / 32.0);
         memory[base + 13] = Math.sin(yawRadians) * 0.5 + 0.5;
         memory[base + 14] = Math.cos(yawRadians) * 0.5 + 0.5;
         memory[base + 15] = trap || RANDOM.nextDouble() < 0.3 ? 1.0 : 0.0;
         memory[base + 16] = moved ? 1.0 : 0.0;
      }

      return memory;
   }

   private static void setRay(final double[] rays, final int dir, final int dist, final double delta,
                              final boolean feet, final boolean head, final boolean water,
                              final boolean hazard, final boolean climb) {
      int base = (dir * NavPilot.RAY_DISTANCES.length + dist) * NavPilot.RAY_VALUES;
      rays[base] = Math.max(-1.0, Math.min(1.0, delta / 3.0)) * 0.5 + 0.5;
      rays[base + 1] = feet ? 1.0 : 0.0;
      rays[base + 2] = head ? 1.0 : 0.0;
      rays[base + 3] = water ? 1.0 : 0.0;
      rays[base + 4] = hazard ? 1.0 : 0.0;
      rays[base + 5] = climb ? 1.0 : 0.0;
   }

   private static void setFar(final double[] far, final int sector, final int ring, final double standable,
                              final double water, final double hazard, final double blocked, final double delta) {
      far[NavPilot.farIndex(sector, ring, 0)] = clamp01(standable);
      far[NavPilot.farIndex(sector, ring, 1)] = clamp01(water);
      far[NavPilot.farIndex(sector, ring, 2)] = clamp01(hazard);
      far[NavPilot.farIndex(sector, ring, 3)] = clamp01(blocked);
      far[NavPilot.farIndex(sector, ring, 4)] = clamp01(delta);
   }

   private static double clamp01(final double value) {
      return Math.max(0.0, Math.min(1.0, value));
   }

   private static List<NavModelTrainer.Sample> expertSamples(final int count) {
      List<NavModelTrainer.Sample> samples = new ArrayList<>();

      for (int i = 0; i < count; i++) {
         NavPilot.Observation o = synthetic();
         int y = List.of(LABELS).indexOf(expert(o).label());
         samples.add(new NavModelTrainer.Sample(NavPilot.features(o), y));
      }

      return samples;
   }

   // ==================== training ====================

   private static void train(final Path file) throws IOException {
      List<NavModelTrainer.Sample> train = new ArrayList<>();
      List<NavModelTrainer.Sample> dev = new ArrayList<>();
      List<NavModelTrainer.Sample> all = expertSamples(12000);

      for (int i = 0; i < all.size(); i++) {
         (i % 10 == 0 ? dev : train).add(all.get(i));
      }

      TinyNet net = new TinyNet(NavPilot.FEATURES, HIDDEN, LABELS);
      NavModelTrainer.initialise(net);
      NavModelTrainer.train(net, train, 150, 0.05, 64);
      System.out.printf(Locale.ROOT, "[pilot] train=%d dev=%d, train acc=%.3f, dev acc=%.3f%n",
         train.size(), dev.size(), NavModelTrainer.accuracy(net, train), NavModelTrainer.accuracy(net, dev));
      NavModelTrainer.write(file, net);

      TinyNet reloaded = TinyNet.parse(Files.newBufferedReader(file, StandardCharsets.UTF_8));
      for (NavPilot.Observation o : examples()) {
         TinyNet.Prediction p = reloaded.predict(NavPilot.features(o));
         System.out.printf(Locale.ROOT, "[pilot] dist=%.1f vert=%.1f water=%b climb=%b feet=%.0f head=%.0f hazard=%.0f dig=%b -> %s (%.2f)%n",
            o.distance(), o.vertical(), o.inWater(), o.climbable(),
            ray(o, 0, 0, 1), ray(o, 0, 0, 2), ray(o, 0, 0, 4), o.digAllowed(),
            p.label(), p.confidence());
      }
   }

   /**
    * Trains a new pilot from a live experience log (the T/E lines {@link NavExperience} writes). Only trips
    * that ended in an arrival contribute ticks, an equal number of synthetic expert samples is mixed in so
    * the model does not forget the basics, and the dev split is by trip. T lines from an older build
    * (different feature count) are skipped, not fatal.
    */
   public static TrainReport trainFromExperience(final Path experience, final Path output) throws IOException {
      Map<Long, List<String[]>> ticks = new LinkedHashMap<>();
      Map<Long, String> outcomes = new HashMap<>();

      for (String line : Files.readAllLines(experience, StandardCharsets.UTF_8)) {
         if (line.isBlank()) {
            continue;
         }

         String[] parts = line.split("\t");

         if (parts.length >= 4 && "T".equals(parts[0])) {
            ticks.computeIfAbsent(Long.parseLong(parts[1]), key -> new ArrayList<>()).add(parts);
         } else if (parts.length >= 3 && "E".equals(parts[0])) {
            outcomes.put(Long.parseLong(parts[1]), parts[2]);
         }
      }

      List<NavModelTrainer.Sample> train = new ArrayList<>();
      List<NavModelTrainer.Sample> dev = new ArrayList<>();
      int trips = 0;
      int index = 0;
      int skipped = 0;

      for (Map.Entry<Long, List<String[]>> entry : ticks.entrySet()) {
         index++;

         if (!"arrived".equals(outcomes.get(entry.getKey()))) {
            continue;
         }

         trips++;
         List<NavModelTrainer.Sample> target = index % 10 == 0 ? dev : train;

         for (String[] t : entry.getValue()) {
            double[] features = new double[t.length - 3];
            for (int i = 3; i < t.length; i++) {
               features[i - 3] = Double.parseDouble(t[i]);
            }

            if (features.length != NavPilot.FEATURES) {
               skipped++;
               continue;
            }

            int y = List.of(LABELS).indexOf(t[2]);
            if (y >= 0) {
               target.add(new NavModelTrainer.Sample(features, y));
            }
         }
      }

      if (skipped > 0) {
         System.out.println("[pilot-train] skipped " + skipped + " tick line(s) from an older feature set");
      }

      if (train.size() < MIN_TICKS) {
         int tickLines = ticks.values().stream().mapToInt(List::size).sum();
         throw new IOException("not enough successful driving experience: " + train.size() + " tick(s) from "
            + trips + " arrived trip(s); the log has " + tickLines + " tick line(s). Turn on"
            + " 'goto neural record on', drive some trips in rules mode (goto drive rules) and let them"
            + " ARRIVE - at least " + MIN_TICKS + " recorded ticks are needed");
      }

      train.addAll(expertSamples(train.size()));
      TinyNet net = new TinyNet(NavPilot.FEATURES, HIDDEN, LABELS);
      NavModelTrainer.initialise(net);
      NavModelTrainer.train(net, train, 120, 0.03, 64);
      double trainAccuracy = NavModelTrainer.accuracy(net, train);
      double devAccuracy = dev.isEmpty() ? trainAccuracy : NavModelTrainer.accuracy(net, dev);
      NavModelTrainer.write(output, net);
      return new TrainReport(trips, train.size(), trainAccuracy, devAccuracy);
   }

   /** Loads the model through the same resource path the navigator uses and prints example decisions. */
   private static void verify() {
      NavPilot pilot = NavPilot.load();
      System.out.println("[verify] pilot.net loaded=" + (pilot != null));

      if (pilot == null) {
         return;
      }

      for (NavPilot.Observation o : examples()) {
         NavPilot.Choice choice = pilot.decide(o);
         System.out.printf(Locale.ROOT, "[verify] dist=%.1f vert=%.1f water=%b climb=%b -> %s (%.2f), expert=%s%n",
            o.distance(), o.vertical(), o.inWater(), o.climbable(),
            choice.action().label(), choice.confidence(), expert(o).label());
      }
   }

   /** Hand-picked situations covering the expert's main branches, for the post-train sanity print. */
   private static List<NavPilot.Observation> examples() {
      List<NavPilot.Observation> out = new ArrayList<>();
      out.add(obs(8.0, 0.0, false, false, false, false, false, true, true, false));
      out.add(obs(1.4, 1.0, false, false, true, false, false, true, true, false));
      out.add(obs(1.4, 0.0, false, false, true, true, false, true, true, false));
      out.add(obs(1.4, 0.0, false, false, true, true, false, true, false, false));
      out.add(obs(3.0, 1.0, true, false, false, false, false, true, true, false));
      out.add(obs(1.0, 3.0, false, true, false, false, false, true, true, false));
      out.add(obs(2.0, 0.0, false, false, false, false, true, true, true, false));
      // A concave trap with a stuck forward history: the expert escapes sideways.
      out.add(obs(6.0, 0.0, false, false, true, true, false, true, true, true));
      return out;
   }

   /** Builds an example observation; {@code trap} fills a stuck forward history and wall-band far field. */
   private static NavPilot.Observation obs(final double distance, final double vertical, final boolean water,
                                           final boolean climb, final boolean feet, final boolean head,
                                           final boolean hazard, final boolean canSprint, final boolean dig,
                                           final boolean trap) {
      double[] rays = new double[RAY_LEN];
      double[] far = new double[FAR_LEN];
      for (int sector = 0; sector < NavPilot.FAR_SECTORS; sector++) {
         for (int ring = 0; ring < NavPilot.FAR_RINGS; ring++) {
            setFar(far, sector, ring, 0.9, 0.0, 0.0, 0.05, 0.5);
         }
      }
      for (int dir = 0; dir < 5; dir++) {
         for (int dist = 0; dist < 3; dist++) {
            boolean ahead = dir == 0;
            setRay(rays, dir, dist, 0.0, ahead && feet, ahead && head, water, ahead && hazard, climb);
         }
      }
      if (trap) {
         for (int ring = 0; ring < 3; ring++) {
            setFar(far, 0, ring, 0.05, 0.0, 0.0, 0.95, 0.5);
         }
         setFar(far, 6, 1, 0.9, 0.0, 0.0, 0.05, 0.5);
      }
      double[] memory = new double[MEM_LEN];
      if (trap) {
         for (int t = NavPilot.MEMORY_TICKS - 5; t < NavPilot.MEMORY_TICKS; t++) {
            int base = NavPilot.memoryIndex(t, 0);
            memory[base + NavPilot.Action.FORWARD.ordinal()] = 1.0;
            memory[base + 12] = Math.min(1.0, distance / 32.0);
            memory[base + 13] = 0.5;
            memory[base + 14] = 1.0;
            memory[base + 15] = 1.0;
            memory[base + 16] = 0.0;
         }
      }
      return new NavPilot.Observation(0.0, 1.0, distance, vertical, !water, water, climb, 0.1,
         canSprint, dig, rays, far, memory);
   }
}