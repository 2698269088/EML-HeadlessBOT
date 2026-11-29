package top.mcocet.hlbot.nav;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import eml.action.BotWorld;

/**
 * Grid search over the cells a player body can occupy, reading nothing but the terrain flags
 * {@link BotWorld} maintains.
 *
 * <p>No {@code net.minecraft} type crosses into this class: the search consumes flag bits and produces
 * plain coordinate steps, which is why the whole navigation package runs against a player snapshot and can
 * be exercised without a game instance.
 *
 * <p>The vanilla {@code PathNavigation} cannot be reused here: it is part of the server's mob AI, expects
 * a full {@code Level} with its chunk source and answers for entity hitboxes. A client holds only the
 * chunks inside its view distance, so "chunk not loaded" is answered as "not passable" - stepping onto
 * unknown ground is how a bot walks off the edge of the world.
 *
 * <p>The move set covers every way plain keyboard input can move a body:
 *
 * <ul>
 *   <li>{@link StepKind#WALK} - into a standable neighbour, sideways or diagonally. A diagonal exists only
 *       when both orthogonal neighbours are clear, so the body never squeezes past a corner;</li>
 *   <li>{@link StepKind#STEP_UP} - one block higher, done by holding the jump key;</li>
 *   <li>{@link StepKind#PARKOUR} - a running jump across a one- or two-cell gap of open air;</li>
 *   <li>{@link StepKind#DROP} - leaving a ledge. Up to three blocks onto dry ground (the deepest harmless
 *       fall), much further when the landing cell is water;</li>
 *   <li>{@link StepKind#SWIM} - a water cell, including straight up or down inside one water column;</li>
 *   <li>{@link StepKind#CLIMB} - along a ladder, vine or scaffolding column, both directions;</li>
 *   <li>{@link StepKind#DIG} - into a cell that is still occupied: the follower clears it first. Whether a
 *       block is worth clearing is answered by {@link DigCost}, so carrying a pickaxe makes stone an
 *       ordinary move while bare hands do not;</li>
 *   <li>{@link StepKind#DIG_DOWN} - a vertical shaft, allowed only above dry solid floor.</li>
 * </ul>
 *
 * <p>Costs are abstract "steps": a walk is 1.0 (1.5 diagonally), a swim 2.0, a climb 1.6, stepping up 1.9,
 * a drop grows with its depth, and clearing a block carries its own mining time. The distance estimate is
 * octile in the horizontal plane plus plain vertical difference, which keeps the search quick on open
 * terrain.
 */
public final class Pathfinder {
   /** How the follower physically enters a cell, and therefore which keys it has to press. */
   public enum StepKind {
      WALK,
      STEP_UP,
      /** A running jump over open air: nothing solid under the cells in between. */
      PARKOUR,
      DROP,
      SWIM,
      CLIMB,
      DIG,
      DIG_DOWN
   }

   /** One cell of a finished route, in the order it has to be visited. */
   public record Step(int x, int y, int z, StepKind kind) {
   }

   /**
    * The answer to one search. When nothing works, {@link #found()} is false and {@link #failure()} says
    * why; {@link #partial()} marks a route that stops at the reachable cell nearest the goal because the
    * work budget ran out first. Returning that best-effort route lets a long request keep moving instead
    * of reporting failure from the starting line.
    */
   public record Result(List<Step> steps, int visited, long millis, String failure, boolean partial) {
      public boolean found() {
         return this.failure == null;
      }
   }

   /**
    * Ticks the best carried tool needs for a cell, or {@code -1} when the block must not be broken at all.
    * Supplied by the caller, because only the client side knows the inventory.
    */
   public interface DigCost {
      int ticks(BotWorld world, int x, int y, int z);
   }

   /**
    * Search limits. {@code maxNodes} caps the work one plan may spend, {@code maxDrop} the deepest fall
    * onto dry ground, {@code maxWaterFall} the deepest dive into water, {@code maxDigTicks} the slowest
    * block still worth mining, and the radii keep the search inside terrain the client holds.
    */
   public record Options(int maxNodes, int maxDrop, int maxWaterFall, int maxDigTicks, boolean allowDig,
                         boolean allowSwim, boolean allowClimb, int maxRadius, int maxRise) {
      public static final Options DEFAULT = new Options(8000, 3, 24, 200, true, true, true, 96, 12);
   }

   // Cost table, in abstract steps. Mining and falling add their own scaled terms on top.
   private static final double WALK_COST = 1.0;
   private static final double CORNER_COST = 1.5;
   private static final double LADDER_COST = 1.6;
   private static final double ASCEND_COST = 1.9;
   private static final double ASCEND_WET_EXTRA = 0.6;
   private static final double SWIM_COST = 2.0;
   private static final double SWIM_VERTICAL_COST = 2.4;
   private static final double MINE_COST = 2.0;
   private static final double SHAFT_COST = 2.5;
   private static final double TICKS_TO_STEPS = 0.02;
   private static final double LEAP_COST = 2.4;
   private static final double LEAP_GAP_EXTRA = 0.6;
   private static final double FALL_DRY_PER_BLOCK = 0.6;
   private static final double FALL_WET_PER_BLOCK = 0.15;

   private static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
   private static final int[][] CORNERS = {{1, 1}, {1, -1}, {-1, 1}, {-1, -1}};

   private Pathfinder() {
   }

   /**
    * Searches a route from {@code (sx, sy, sz)} to {@code (tx, ty, tz)}. The start cell does not have to be
    * standable - the body may be swimming or mid-fall when the request arrives.
    *
    * <p>{@code surcharge} (nullable) inflates the cost of individual cells. The follower adds one wherever
    * the body repeatedly failed to make progress, so the next search naturally detours around a troubled
    * spot instead of declaring the whole trip impossible.
    */
   public static Result find(final BotWorld world, final int sx, final int sy, final int sz,
                             final int tx, final int ty, final int tz, final Options wanted,
                             final Map<Long, Double> surcharge, final DigCost digCost) {
      return find(world, sx, sy, sz, tx, ty, tz, wanted, PathCosts.DEFAULT, surcharge, digCost);
   }

   /**
    * The same search with an explicit {@link PathCosts} table: what each vanilla-style cell category is
    * worth (wading, sticky floors, the neighbourhood of hazards, floors that hurt). Callers pass their
    * own table to change preferences - a mob-like route, a route that ignores water entirely, and so on.
    */
   public static Result find(final BotWorld world, final int sx, final int sy, final int sz,
                             final int tx, final int ty, final int tz, final Options wanted,
                             final PathCosts costs, final Map<Long, Double> surcharge, final DigCost digCost) {
      long clock = System.nanoTime();
      Options limits = wanted == null ? Options.DEFAULT : wanted;
      PathCosts prices = costs == null ? PathCosts.DEFAULT : costs;

      if (!world.isChunkLoaded(tx, tz)) {
         return new Result(List.of(), 0, 0L, "target chunk not loaded", false);
      }

      Map<Long, Double> costSoFar = new HashMap<>();
      Map<Long, Parent> ancestry = new HashMap<>();
      PriorityQueue<Candidate> queue = new PriorityQueue<>((a, b) -> Double.compare(a.priority, b.priority));

      long startKey = pack(sx, sy, sz);
      costSoFar.put(startKey, 0.0);
      queue.add(new Candidate(sx, sy, sz, 0.0, estimate(sx, sy, sz, tx, ty, tz)));

      int expanded = 0;

      // Best-effort tracking: the expanded cell nearest the goal, returned when the budget runs dry.
      int nearX = sx;
      int nearY = sy;
      int nearZ = sz;
      double nearest = estimate(sx, sy, sz, tx, ty, tz);

      while (!queue.isEmpty()) {
         Candidate head = queue.poll();
         long headKey = pack(head.x, head.y, head.z);
         Double recorded = costSoFar.get(headKey);

         // The queue may hold an outdated copy of this cell; a cheaper arrival has replaced it meanwhile.
         if (recorded != null && head.cost > recorded) {
            continue;
         }

         if (head.x == tx && head.y == ty && head.z == tz) {
            return new Result(unroll(ancestry, tx, ty, tz), expanded, elapsed(clock), null, false);
         }

         double toGoal = estimate(head.x, head.y, head.z, tx, ty, tz);
         if (toGoal < nearest) {
            nearest = toGoal;
            nearX = head.x;
            nearY = head.y;
            nearZ = head.z;
         }

         if (++expanded > limits.maxNodes()) {
            return bestEffort(ancestry, nearX, nearY, nearZ, expanded, clock);
         }

         expand(world, head.x, head.y, head.z, limits, prices, digCost, (nx, ny, nz, kind, price) -> {
            if (Math.abs(nx - sx) > limits.maxRadius() || Math.abs(nz - sz) > limits.maxRadius()) {
               return;
            }

            if (Math.abs(ny - sy) > limits.maxRise()) {
               return;
            }

            long nextKey = pack(nx, ny, nz);
            double arrival = head.cost + price + (surcharge == null ? 0.0 : surcharge.getOrDefault(nextKey, 0.0));
            Double existing = costSoFar.get(nextKey);

            if (existing != null && existing <= arrival) {
               return;
            }

            costSoFar.put(nextKey, arrival);
            ancestry.put(nextKey, new Parent(head.x, head.y, head.z, kind));
            queue.add(new Candidate(nx, ny, nz, arrival, arrival + estimate(nx, ny, nz, tx, ty, tz)));
         });
      }

      return new Result(List.of(), expanded, elapsed(clock), "no route", false);
   }

   /** The route to the closest reachable cell, or a failure when even the start never produced a parent. */
   private static Result bestEffort(final Map<Long, Parent> ancestry, final int x, final int y, final int z,
                                    final int expanded, final long clock) {
      if (ancestry.get(pack(x, y, z)) == null) {
         return new Result(List.of(), expanded, elapsed(clock), "node budget exhausted", false);
      }

      return new Result(unroll(ancestry, x, y, z), expanded, elapsed(clock), null, true);
   }

   // ---------- move generation ----------

   /** Receives one legal move: target cell, how it is entered, and its price. */
   private interface MoveSink {
      void accept(int x, int y, int z, StepKind kind, double cost);
   }

   private static void expand(final BotWorld world, final int x, final int y, final int z,
                              final Options limits, final PathCosts costs, final DigCost digCost,
                              final MoveSink sink) {
      sideways(world, x, y, z, limits, costs, digCost, sink);
      diagonals(world, x, y, z, costs, sink);
      vertical(world, x, y, z, limits, digCost, sink);
      leaps(world, x, y, z, costs, sink);
   }

   /** Orthogonal neighbours: plain walks, stepping up, stepping off, or mining through. */
   private static void sideways(final BotWorld world, final int x, final int y, final int z,
                                final Options limits, final PathCosts costs, final DigCost digCost,
                                final MoveSink sink) {
      boolean soaked = world.isWater(x, y, z);

      for (int[] side : SIDES) {
         int nx = x + side[0];
         int nz = z + side[1];

         if (world.isStandable(nx, y, nz)) {
            sink.accept(nx, y, nz, StepKind.WALK,
               WALK_COST + wadeExtra(world, nx, y, nz, costs) + groundPrice(world, nx, y, nz, costs));
            continue;
         }

         if (limits.allowSwim() && swimmable(world, nx, y, nz)) {
            sink.accept(nx, y, nz, StepKind.SWIM, SWIM_COST);
            continue;
         }

         if (clear(world, x, y + 2, z) && world.isStandable(nx, y + 1, nz)) {
            sink.accept(nx, y + 1, nz, StepKind.STEP_UP,
               ASCEND_COST + (soaked ? ASCEND_WET_EXTRA : 0.0) + groundPrice(world, nx, y + 1, nz, costs));
            continue;
         }

         fallOff(world, nx, y, nz, limits, costs, sink);

         if (limits.allowDig() && digCost != null && clear(world, nx, y + 1, nz) && solidUnder(world, nx, y, nz)) {
            int ticks = digCost.ticks(world, nx, y, nz);

            if (ticks >= 0 && ticks <= limits.maxDigTicks()) {
               sink.accept(nx, y, nz, StepKind.DIG, MINE_COST + ticks * TICKS_TO_STEPS);
            }
         }
      }
   }

   /**
    * Diagonal neighbours. The body passes through both orthogonal neighbours on its way, so both of them -
    * at foot and at head height - must be clear. Without that rule the route would shave corners the
    * collision box cannot actually pass.
    */
   private static void diagonals(final BotWorld world, final int x, final int y, final int z,
                                 final PathCosts costs, final MoveSink sink) {
      for (int[] corner : CORNERS) {
         int nx = x + corner[0];
         int nz = z + corner[1];

         if (!world.isStandable(nx, y, nz)) {
            continue;
         }

         if (!clear(world, nx, y, z) || !clear(world, x, y, nz)
            || !clear(world, nx, y + 1, z) || !clear(world, x, y + 1, nz)) {
            continue;
         }

         sink.accept(nx, y, nz, StepKind.WALK,
            CORNER_COST + wadeExtra(world, nx, y, nz, costs) + groundPrice(world, nx, y, nz, costs));
      }
   }

   /** Inside one column: swimming or sinking through water, riding a climbable up or down, or boring a shaft. */
   private static void vertical(final BotWorld world, final int x, final int y, final int z,
                                final Options limits, final DigCost digCost, final MoveSink sink) {
      boolean soaked = world.isWater(x, y, z);
      boolean hanging = world.isClimbable(x, y, z);

      if (limits.allowSwim() && (soaked || swimmable(world, x, y + 1, z))) {
         // Straight up toward the surface, or straight down to the pool floor.
         if (swimmable(world, x, y + 1, z)) {
            sink.accept(x, y + 1, z, StepKind.SWIM, SWIM_VERTICAL_COST);
         }

         if (swimmable(world, x, y - 1, z)) {
            sink.accept(x, y - 1, z, StepKind.SWIM, SWIM_VERTICAL_COST);
         }
      }

      if (limits.allowClimb() && (hanging || world.isClimbable(x, y + 1, z))) {
         if (world.isClimbable(x, y + 1, z)) {
            sink.accept(x, y + 1, z, StepKind.CLIMB, LADDER_COST);
         }

         if (world.isClimbable(x, y - 1, z)) {
            sink.accept(x, y - 1, z, StepKind.CLIMB, LADDER_COST);
         }
      }

      if (limits.allowDig() && digCost != null && y - 1 > world.minY()) {
         // A vertical shaft: never into water or something dangerous, and only above solid floor.
         int ticks = digCost.ticks(world, x, y - 1, z);
         boolean harmless = !swimmable(world, x, y - 1, z) && !world.isHazard(x, y - 1, z);
         boolean touchdown = solidUnder(world, x, y - 1, z) && clear(world, x, y - 1, z);

         if (ticks >= 0 && ticks <= limits.maxDigTicks() && harmless && touchdown) {
            sink.accept(x, y - 1, z, StepKind.DIG_DOWN, SHAFT_COST + ticks * TICKS_TO_STEPS);
         }
      }
   }

   /**
    * A straight running jump across a one- or two-cell gap: the cells flown over must be air above a hole
    * (solid ground underneath would make it a walk, not a jump), and the far side must be standable.
    */
   private static void leaps(final BotWorld world, final int x, final int y, final int z,
                             final PathCosts costs, final MoveSink sink) {
      for (int[] side : SIDES) {
         int dx = side[0];
         int dz = side[1];

         for (int gap = 1; gap <= 2; gap++) {
            int landX = x + dx * (gap + 1);
            int landZ = z + dz * (gap + 1);

            if (!world.isStandable(landX, y, landZ)) {
               continue;
            }

            boolean flyable = true;

            for (int i = 1; i <= gap && flyable; i++) {
               int mx = x + dx * i;
               int mz = z + dz * i;

               flyable = clear(world, mx, y, mz) && clear(world, mx, y + 1, mz) && !solidUnder(world, mx, y, mz);
            }

            if (flyable) {
               sink.accept(landX, y, landZ, StepKind.PARKOUR,
                  LEAP_COST + gap * LEAP_GAP_EXTRA + groundPrice(world, landX, y, landZ, costs));
            }
         }
      }
   }

   /** The first usable landing below {@code (x, z)}: shallow over dry ground, generous into water. */
   private static void fallOff(final BotWorld world, final int x, final int y, final int z,
                               final Options limits, final PathCosts costs, final MoveSink sink) {
      for (int depth = 1; depth <= limits.maxWaterFall(); depth++) {
         if (!clear(world, x, y - depth + 1, z)) {
            return;
         }

         if (swimmable(world, x, y - depth, z)) {
            sink.accept(x, y - depth, z, StepKind.DROP, WALK_COST + FALL_WET_PER_BLOCK * depth);
            return;
         }

         if (depth > limits.maxDrop()) {
            return;
         }

         if (world.isStandable(x, y - depth, z)) {
            sink.accept(x, y - depth, z, StepKind.DROP,
               WALK_COST + FALL_DRY_PER_BLOCK * depth + groundPrice(world, x, y - depth, z, costs));
            return;
         }
      }
   }

   // ---------- terrain predicates ----------

   /** The body can occupy this cell: no collision, nothing dangerous, and the chunk is loaded. */
   private static boolean clear(final BotWorld world, final int x, final int y, final int z) {
      return (world.flags(x, y, z) & BotWorld.PASSABLE) != 0;
   }

   /** Something solid enough to carry a body sits in this cell. */
   private static boolean solidUnder(final BotWorld world, final int x, final int y, final int z) {
      return (world.flags(x, y - 1, z) & BotWorld.FLOOR) != 0;
   }

   /** Water a body can swim through; unknown chunks answer false. */
   private static boolean swimmable(final BotWorld world, final int x, final int y, final int z) {
      return world.isWater(x, y, z) && world.isChunkLoaded(x, z);
   }

   /** Feet and head free with a floor underneath. Public: the navigator resolves target columns with it. */
   public static boolean standable(final BotWorld world, final int x, final int y, final int z) {
      return world.isStandable(x, y, z);
   }

   /** Wading is priced by the cost table, so preferences can make water cheap or mob-expensive. */
   private static double wadeExtra(final BotWorld world, final int x, final int y, final int z,
                                   final PathCosts costs) {
      return world.isWater(x, y, z) ? costs.water() : 0.0;
   }

   /**
    * The extra price of occupying this cell because of what is under and around it - the neighbourhood
    * check vanilla mobs do: a floor that hurts or sticks costs its price directly, and a hazard source one
    * cell away (fire, lava, cactus...) makes the cell expensive without forbidding it, so routes bend
    * around a lava pool instead of hugging its rim.
    */
   private static double groundPrice(final BotWorld world, final int x, final int y, final int z,
                                     final PathCosts costs) {
      int under = world.pathKind(x, y - 1, z);

      if (under == BotWorld.KIND_DANGER_FLOOR) {
         return costs.dangerFloor();
      }

      if (under == BotWorld.KIND_STICKY) {
         return costs.sticky();
      }

      return dangerAdjacent(world, x, y, z) ? costs.danger() : 0.0;
   }

   /** A hazard source one step to any side, at body height. The floor itself was already priced above. */
   private static boolean dangerAdjacent(final BotWorld world, final int x, final int y, final int z) {
      return world.isHazard(x + 1, y, z) || world.isHazard(x - 1, y, z)
         || world.isHazard(x, y, z + 1) || world.isHazard(x, y, z - 1);
   }

   /**
    * Octile distance in the horizontal plane plus the vertical difference. Admissible for the cost table
    * above, so the first goal popped from the queue is reached by a cheapest route.
    */
   private static double estimate(final int x, final int y, final int z, final int tx, final int ty, final int tz) {
      double wide = Math.abs(x - tx);
      double deep = Math.abs(z - tz);
      double diagonal = Math.min(wide, deep);
      double straight = Math.max(wide, deep) - diagonal;
      return straight + 1.41 * diagonal + Math.abs(y - ty);
   }

   // ---------- bookkeeping ----------

   /** Packs one cell into a long: 26 bits per horizontal axis, 12 vertical - plenty for one route. */
   private static long pack(final int x, final int y, final int z) {
      return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
   }

   /** Walks the parent chain from the goal back to the start and returns it in visit order. */
   private static List<Step> unroll(final Map<Long, Parent> ancestry, final int tx, final int ty, final int tz) {
      List<Step> route = new ArrayList<>();
      int x = tx;
      int y = ty;
      int z = tz;

      while (true) {
         Parent parent = ancestry.get(pack(x, y, z));
         if (parent == null) {
            break;
         }

         route.add(new Step(x, y, z, parent.kind));
         x = parent.x;
         y = parent.y;
         z = parent.z;
      }

      Collections.reverse(route);
      return route;
   }

   private static long elapsed(final long clock) {
      return (System.nanoTime() - clock) / 1_000_000L;
   }

   /** One queued cell: where it is, the cheapest known cost to reach it, and cost plus estimate. */
   private record Candidate(int x, int y, int z, double cost, double priority) {
   }

   /** Where a cell was reached from, and by which kind of move. */
   private record Parent(int x, int y, int z, StepKind kind) {
   }
}
