package top.mcocet.hlbot.nav.neural;

import java.io.File;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * The per-tick driving network: unlike {@link NavBrain}, which only picks a planning strategy for the next
 * leg, this one looks at the body and the ground around it and answers with the KEY COMBINATION to press
 * this tick. It is the piece that lets the neural side actually drive the body instead of advising the
 * rule follower.
 *
 * <p>The observation has four blocks, all pure data so the offline trainer can synthesise them:
 * <ul>
 *   <li><b>scalars</b> (10): subgoal-relative bearing/distance/height and the body state;</li>
 *   <li><b>near rays</b> (90): 5 directions x 3 blocks x 6 facts - what the keys act on right now;</li>
 *   <li><b>far field</b> (160): 8 sectors x 4 rings x 5 statistics out to the configured view radius
 *       (default 32 blocks = two chunks) - the long-range structure a 3-block ray cannot see;</li>
 *   <li><b>memory</b> (136): the last {@link #MEMORY_TICKS} ticks of action + progress, so the network
 *       can learn "that direction already failed" instead of repeating it forever. A feedforward net
 *       with frame stacking is the zero-dependency answer to recurrence.</li>
 * </ul>
 *
 * <p>The action space is a small set of discrete key combinations, exactly what {@link TinyNet}'s softmax
 * output expresses. Training is behavioural cloning of a memory-aware expert ({@link NavPilotTrainer});
 * nothing here learns at runtime.
 */
public final class NavPilot {
   /** Scalar block length. */
   public static final int SCALARS = 10;
   /** Ray directions relative to the subgoal bearing, in degrees. */
   public static final double[] RAY_DEGREES = {0.0, 35.0, -35.0, 70.0, -70.0};
   /** Sample distances along each ray, in blocks. */
   public static final int[] RAY_DISTANCES = {1, 2, 3};
   /** Values per ray sample: ground delta, feet blocked, head blocked, water, hazard, climbable. */
   public static final int RAY_VALUES = 6;
   /** Far-field sectors (0 = toward the subgoal, then clockwise in 45 degree steps). */
   public static final int FAR_SECTORS = 8;
   /** Far-field rings as fractions of the view radius: (0, R/8], (R/8, R/4], (R/4, R/2], (R/2, R]. */
   public static final int FAR_RINGS = 4;
   /** Values per sector-ring: standable, water, hazard, blocked fractions and mean ground delta. */
   public static final int FAR_VALUES = 5;
   /** Ticks of action+progress history the network sees (oldest first). */
   public static final int MEMORY_TICKS = 8;
   /** Values per remembered tick: 12 action one-hot + distance + yaw sin/cos + ahead blocked + moved. */
   public static final int MEMORY_VALUES = 17;

   /** Feature vector length; models and experience lines with any other length are rejected up front. */
   public static final int FEATURES = SCALARS
      + RAY_DEGREES.length * RAY_DISTANCES.length * RAY_VALUES
      + FAR_SECTORS * FAR_RINGS * FAR_VALUES
      + MEMORY_TICKS * MEMORY_VALUES;

   /** Default far-field radius in blocks (two chunks); bot.yml's navigation.viewRadius overrides it. */
   public static final int DEFAULT_VIEW_RADIUS = 32;

   /**
    * One tick of driving, as a discrete key combination. The executor releases every key first, aims at the
    * subgoal for the moving actions, and then presses exactly what the name says; {@code jump} doubles as
    * climb-up and {@code sprint_jump} as the swim stroke, because those are the same keys in vanilla.
    */
   public enum Action {
      IDLE,
      ALIGN,
      FORWARD,
      SPRINT,
      JUMP,
      SPRINT_JUMP,
      CLIMB_DOWN,
      LEFT,
      RIGHT,
      BACK,
      SNEAK_FORWARD,
      DIG;

      public String label() {
         return this.name().toLowerCase(java.util.Locale.ROOT);
      }
   }

   /**
    * What the network sees this tick. Scalars are raw observations; {@link #features} normalises them.
    *
    * @param yawErrorSin sine of (bearing to subgoal - body yaw), wrapped to [-180, 180] degrees
    * @param yawErrorCos cosine of the same error
    * @param distance    horizontal blocks to the subgoal centre
    * @param vertical    subgoal feet height minus body feet height (positive: the subgoal is above)
    * @param onGround    the body stands on something
    * @param inWater     the body is submerged
    * @param climbable   the body's own cell is a ladder/vine/scaffolding
    * @param speed       horizontal speed in blocks per tick
    * @param canSprint   fed enough to sprint
    * @param digAllowed  the request permits breaking blocks
    * @param rays        90 near-field values, see {@link #RAY_DEGREES}/{@link #RAY_DISTANCES}
    * @param farField    160 sector-ring statistics out to the view radius, already normalised
    * @param memory      136 values: {@link #MEMORY_TICKS} remembered ticks, oldest first, each
    *                    {@link #MEMORY_VALUES} values (action one-hot, distance, yaw sin/cos, ahead
    *                    blocked, moved), already normalised; zero-filled before the trip has history
    */
   public record Observation(
      double yawErrorSin,
      double yawErrorCos,
      double distance,
      double vertical,
      boolean onGround,
      boolean inWater,
      boolean climbable,
      double speed,
      boolean canSprint,
      boolean digAllowed,
      double[] rays,
      double[] farField,
      double[] memory
   ) {
   }

   /** The action the network chose, with its softmax confidence (the hybrid gate reads it). */
   public record Choice(Action action, float confidence) {
   }

   private final TinyNet net;

   private NavPilot(final TinyNet net) {
      this.net = net;
   }

   /** The bundled model, or null when it cannot be loaded or no longer matches the features. */
   public static NavPilot load() {
      TinyNet net = TinyNet.load("/models/pilot.net");
      return usable(net) ? new NavPilot(net) : null;
   }

   /**
    * A model trained from live ticks wins over the bundled one: {@code goto neural train} writes it next to
    * bot.yml, and deleting that file is the rollback to the bundled default. A model from an older build
    * (different feature count) is ignored rather than crashing the driver.
    */
   public static NavPilot load(final File customModel) {
      if (customModel != null && customModel.isFile()) {
         try (Reader reader = Files.newBufferedReader(customModel.toPath(), StandardCharsets.UTF_8)) {
            TinyNet net = TinyNet.parse(reader);
            if (usable(net)) {
               return new NavPilot(net);
            }
         } catch (Exception ignored) {
            // A malformed custom model falls back to the bundled one rather than disabling the pilot.
         }
      }

      return load();
   }

   /** A model is usable only when it expects exactly the feature vector this build produces. */
   private static boolean usable(final TinyNet net) {
      return net != null && net.inputs == FEATURES;
   }

   /** The label order the trainer and the experience log share. */
   public static String[] labels() {
      String[] labels = new String[Action.values().length];
      for (int i = 0; i < labels.length; i++) {
         labels[i] = Action.values()[i].label();
      }
      return labels;
   }

   public Choice decide(final Observation observation) {
      TinyNet.Prediction prediction = this.net.predict(features(observation));
      return new Choice(actionOf(prediction.label()), prediction.confidence());
   }

   /** Maps a model label back to an action; an unknown label keeps the body moving forward. */
   public static Action actionOf(final String label) {
      for (Action action : Action.values()) {
         if (action.label().equals(label)) {
            return action;
         }
      }

      return Action.FORWARD;
   }

   /** The exact vector the network sees; also what the experience log stores for retraining. */
   public static double[] features(final Observation o) {
      double[] out = new double[FEATURES];
      out[0] = o.yawErrorSin() * 0.5 + 0.5;
      out[1] = o.yawErrorCos() * 0.5 + 0.5;
      out[2] = Math.min(1.0, o.distance() / 32.0);
      out[3] = Math.max(-1.0, Math.min(1.0, o.vertical() / 8.0)) * 0.5 + 0.5;
      out[4] = o.onGround() ? 1.0 : 0.0;
      out[5] = o.inWater() ? 1.0 : 0.0;
      out[6] = o.climbable() ? 1.0 : 0.0;
      out[7] = Math.min(1.0, o.speed() / 0.6);
      out[8] = o.canSprint() ? 1.0 : 0.0;
      out[9] = o.digAllowed() ? 1.0 : 0.0;

      int cursor = SCALARS;
      cursor = copy(out, cursor, o.rays(), RAY_DEGREES.length * RAY_DISTANCES.length * RAY_VALUES);
      cursor = copy(out, cursor, o.farField(), FAR_SECTORS * FAR_RINGS * FAR_VALUES);
      copy(out, cursor, o.memory(), MEMORY_TICKS * MEMORY_VALUES);
      return out;
   }

   private static int copy(final double[] out, final int at, final double[] block, final int expected) {
      if (block != null) {
         for (int i = 0; i < expected && i < block.length; i++) {
            out[at + i] = block[i];
         }
      }
      return at + expected;
   }

   /** Index of one far-field value: sector, ring, statistic. */
   public static int farIndex(final int sector, final int ring, final int value) {
      return (sector * FAR_RINGS + ring) * FAR_VALUES + value;
   }

   /** Index of one remembered tick value: tick (0 = oldest), value. */
   public static int memoryIndex(final int tick, final int value) {
      return tick * MEMORY_VALUES + value;
   }
}