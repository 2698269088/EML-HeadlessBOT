package top.mcocet.hlbot.nav;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import eml.action.BotControls;
import eml.action.BotPlayer;
import eml.action.BotWorld;
import top.mcocet.hlbot.nav.neural.NavBrain;
import top.mcocet.hlbot.nav.neural.NavExperience;
import top.mcocet.hlbot.nav.neural.NavModelTrainer;
import top.mcocet.hlbot.nav.neural.NavPilot;
import top.mcocet.hlbot.nav.neural.NavPilotTrainer;

/**
 * The bot's traveller: asks {@link Pathfinder} for grid routes, then presses vanilla input keys through
 * {@link BotControls} until the trip is done. On top of walking it also glides with an elytra and drives
 * boats, carts and horses.
 *
 * <p>No {@code net.minecraft} type is imported - not the client, not the player, not even the console.
 * Every tick the navigator receives a {@link BotPlayer} snapshot, talks to the primitive facades
 * {@link BotWorld} and {@link BotControls}, and emits message keys through {@link NavOutput}. Everything it
 * decides with is already reduced to numbers and flags, which is also what makes it callable from a plugin
 * thread.
 *
 * <h2>Travel modes</h2>
 *
 * <ul>
 *   <li>{@link Mode#WALK} - follows the grid route from {@link Pathfinder}: walk, jump, drop, swim, climb,
 *       dig.</li>
 *   <li>{@link Mode#FLY} - an elytra trip to a point: open the wings, hold a cruise altitude, spend
 *       fireworks, and dive onto the target. A directed glide, not terrain-aware flight planning.</li>
 *   <li>{@link Mode#RIDE} - board the nearest suitable boat, minecart or horse, drive to a point, dismount.</li>
 * </ul>
 *
 * <p>With {@code navigation.neural} in bot.yml (or {@code goto neural on}), each (re-)plan may first ask a
 * tiny bundled network ({@link top.mcocet.hlbot.nav.neural.NavBrain}) how the next leg should be travelled:
 * a normal, wider or dig-friendly walk, swimming, flying, riding, tunnelling straight, or stopping. Its
 * inputs are the road ahead - a corridor sampled toward the target - the terrain around the body, and the
 * means at hand (elytra, a nearby vehicle). The strategy network only chooses among the existing modes and
 * option presets; the keys themselves are produced according to the driving mode ({@code goto drive}): the
 * rule follower (rules), a per-tick driving network with a rule fallback (hybrid), or that network alone
 * (neural). The driving network ({@link top.mcocet.hlbot.nav.neural.NavPilot}) sees the body and the ground
 * immediately around it and answers with the key combination to press this tick.
 *
 * <h2>Threading</h2>
 *
 * <p>Requests (the {@code goto} command, plugin calls) are queued from any thread and applied at the start
 * of a tick, so the caller's thread never touches input keys; the tick itself only ever runs on the client
 * thread. The published state is volatile, so a status read from another thread cannot observe half a
 * route.
 *
 * <h2>Following rules, and why they look this way</h2>
 *
 * <p>Arrival means occupying the destination <em>cell</em>, not standing on its exact centre; a sprint may
 * overshoot and the waypoints passed are simply fast-forwarded; a step up is only jumped once the body is
 * lined up and close; sprinting requires a safe landing beyond the next waypoint; and a waypoint that takes
 * far longer than it cost gets the route recomputed with an extra price on the failing cell instead of a
 * blacklist. The creative-flight ability flag is cleared every tick, because in creative the jump key is
 * also the ascend key - one hop would otherwise turn into a take-off.
 */
public final class Navigator {
   /** One bot per process, like the rest of the client: one navigator too. */
   public static final Navigator INSTANCE = new Navigator();

   /** Distance to a waypoint's centre at which the follower aims at the next one. */
   private static final double REACH = 0.55;
   /** Block reach for mining, kept under the server's 4.5 so a click is never rejected. */
   private static final double MINE_REACH = 3.5;
   /** Heading agreement above which two waypoints count as one straight run (about 30 degrees). */
   private static final double HEADING_ALIGN = 0.87;
   /** Ticks one waypoint may take before the route is recomputed around it. */
   private static final int MOVE_TICKS = 60;
   private static final int MINE_TICKS = 220;
   /** How often the terrain cache is dropped, so a long walk sees blocks that changed since the plan. */
   private static final int TERRAIN_REFRESH = 40;
   /** Recomputes allowed per request before the walk is abandoned. */
   private static final int SEARCH_LIMIT = 4;
   /** Extra price given to a cell the body failed to get through; a detour, not a ban. */
   private static final double DETOUR_COST = 8.0;
   /** Sprinting burns food; below this vanilla refuses it anyway. */
   private static final int SPRINT_FOOD = 7;
   /** How long an airborne request waits for the ground before giving up (20 s). */
   private static final int FOOTING_TICKS = 400;
   /** Elytra: ticks allowed to open the wings, and between fireworks. */
   private static final int WING_TICKS = 200;
   private static final int ROCKET_DELAY = 40;
   private static final int SITE_RADIUS = 16;
   /** Vehicle: search radius and ticks allowed to board something. */
   private static final double SADDLE_RANGE = 8.0;
   private static final int SADDLE_TICKS = 100;
   /** Trip budget for the non-grid modes (5 minutes). */
   private static final int VOYAGE_TICKS = 6000;
   /** Pure-neural driving: progress demanded within the stall window, and the window itself. */
   private static final double NEURAL_PROGRESS = 0.1;
   private static final int NEURAL_STALL_TICKS = 100;
   /** Below this softmax confidence the hybrid driver hands the tick back to the rules. */
   private static final float PILOT_CONFIDENCE = 0.45F;

   /** What the navigator is currently doing. */
   public enum Mode {
      IDLE,
      /** The target is known but the body is still airborne (dropped out of creative flight): land first. */
      WAITING,
      WALK,
      FLY,
      RIDE
   }

   private enum GlideStage {
      OPEN,
      CRUISE,
      DIVE
   }

   private enum SaddleStage {
      BOARD,
      DRIVE,
      LEAVE
   }

   private enum RequestKind {
      COMMAND,
      WALK,
      FLY,
      RIDE,
      STOP
   }

   private record Request(RequestKind kind, int x, int y, int z, boolean dig, String[] tokens) {
   }

   private BotWorld world;
   private BotControls controls;
   private NavOutput output;

   private final Deque<Request> inbox = new ArrayDeque<>();
   private final Map<Long, Double> detours = new HashMap<>();

   private volatile Mode mode = Mode.IDLE;
   private volatile String detail = "";
   private volatile List<Pathfinder.Step> route = List.of();
   private volatile int cursor;
   private volatile int elapsed;
   private volatile int searches;
   private volatile int goalX;
   private volatile int goalY;
   private volatile int goalZ;

   private Pathfinder.Options options = Pathfinder.Options.DEFAULT;
   /** What the vanilla-style cell categories are worth; swappable, so preferences can be retuned live. */
   private volatile PathCosts costs = PathCosts.DEFAULT;
   private int pointTicks;
   private int idleCount;
   private int hopChain;
   private int airTicks;
   private int tickBudget;
   private long begunAt;
   private double anchorX;
   private double anchorZ;

   private GlideStage glideStage = GlideStage.OPEN;
   private double cruiseY;
   /** Height the opening climb aims for before the wings are spread. */
   private double climbTo;
   private int rocketTimer;
   private int approachX;
   private int approachY;
   private int approachZ;
   private boolean siteLocked;

   /** Smart mode: pick the means by distance up front, instead of only escalating when the walk fails. */
   private boolean autoPick;

   /**
    * The operator's standing preference, set with {@code goto mode}: AUTO is the old behaviour, FLY takes
    * the elytra whenever there is one, DIG insists on breaking/placing through obstacles, MOVE never
    * escalates away from walking/swimming, RIDE takes a vehicle whenever one is nearby.
    */
   public enum Preference {
      AUTO,
      FLY,
      DIG,
      MOVE,
      RIDE
   }

   private volatile Preference preference = Preference.AUTO;

   /** Neural planning strategy: off unless bot.yml's navigation.neural or `goto neural on` enables it. */
   private volatile boolean brainOn;
   /** Persists a `goto neural on|off` toggle; wired by the application, which owns bot.yml. */
   private java.util.function.Consumer<Boolean> brainPersist;
   /** Experience recording for `goto neural train` (navigation.record), off by default. */
   private volatile boolean logging;
   private java.util.function.Consumer<Boolean> loggingPersist;
   private java.io.File modelFile;
   private java.io.File journalFile;
   private NavExperience journal;
   /** Identifies the current trip in the experience log; decisions and the outcome share it. */
   private long tripSeq;
   private boolean tripLogged;
   private volatile NavBrain thinker;
   private volatile boolean thinkerLoaded;

   /** How the walking keys are produced: the rule follower, a neural pilot with a rule fallback, or the pilot alone. */
   public enum DriveMode {
      RULES,
      HYBRID,
      NEURAL
   }

   private volatile DriveMode driveMode = DriveMode.RULES;
   /** Persists a {@code goto drive} choice; wired by the application, which owns bot.yml. */
   private java.util.function.Consumer<String> drivePersist;
   private java.io.File pilotModelFile;
   private volatile NavPilot pilot;
   private volatile boolean pilotLoaded;
   /** Pure-neural watchdog: the closest the body has been to the goal, and ticks without progress. */
   private double neuralBestDist;
   private int neuralStallTicks;
   /** Far-field radius in blocks; bot.yml's navigation.viewRadius, clamped to 8..64. */
   private volatile int viewRadius = NavPilot.DEFAULT_VIEW_RADIUS;
   /** Frame-stack memory: the last MEMORY_TICKS ticks of action+progress, oldest first. */
   private final double[] memory = new double[NavPilot.MEMORY_TICKS * NavPilot.MEMORY_VALUES];
   private double lastTickX = Double.NaN;
   private double lastTickZ = Double.NaN;
   /** Far-field statistics change slowly; recomputed every 4 ticks and reused in between. */
   private double[] farField;
   private int farFieldTick = -100;
   private int farFieldRadius;
   /** Consecutive failed plans in this trip; a feature of the brain, and reset by any successful plan. */
   private int failures;
   private SaddleStage saddleStage = SaddleStage.BOARD;
   private int saddleTicks;
   private int exitTicks;
   /** True when the trip actually needs water: boats are then the right vehicle, not whatever is nearest. */
   private boolean boatPreferred;

   private Navigator() {
   }

   /** Called once from the application: wires the primitive facades and the message sink. */
   public void install(final BotWorld world, final BotControls controls, final NavOutput output) {
      this.world = world;
      this.controls = controls;
      this.output = output;
   }

   /**
    * Wires the neural planning switch: the initial values come from bot.yml ({@code navigation.neural} and
    * {@code navigation.record}), and the persist callbacks write back the corresponding {@code goto neural}
    * toggles. The model itself is loaded lazily on the first neurally-planned leg, so a bot that never
    * enables it pays nothing. {@code modelFile} is where {@code goto neural train} writes the model it
    * produces; {@code journalFile} is the log that training reads.
    */
   public void installNeural(final boolean enabled, final java.util.function.Consumer<Boolean> persist,
                             final boolean record, final java.util.function.Consumer<Boolean> recordPersist,
                             final java.io.File customModelFile, final java.io.File experienceFile) {
      this.brainOn = enabled;
      this.brainPersist = persist;
      this.logging = record;
      this.loggingPersist = recordPersist;
      this.modelFile = customModelFile;
      this.journalFile = experienceFile;

      try {
         this.journal = new NavExperience(experienceFile);
      } catch (java.io.IOException e) {
         this.journal = null;
      }
   }

   /**
    * Wires the driving-mode switch: the initial value comes from bot.yml ({@code navigation.drive}), the
    * persist callback writes back a {@code goto drive} choice, and {@code pilotModelFile} is where live
    * retraining writes the custom pilot (deleting it rolls back to the bundled model).
    */
   public void installDrive(final String initial, final java.util.function.Consumer<String> persist,
                            final java.io.File pilotModelFile) {
      this.driveMode = parseDrive(initial);
      this.drivePersist = persist;
      this.pilotModelFile = pilotModelFile;
   }

   private static DriveMode parseDrive(final String value) {
      if (value != null) {
         for (DriveMode mode : DriveMode.values()) {
            if (mode.name().equalsIgnoreCase(value.trim())) {
               return mode;
            }
         }
      }

      return DriveMode.RULES;
   }

   /** The current driving mode (rules / hybrid / neural). */
   public DriveMode driveMode() {
      return this.driveMode;
   }

   /** Sets the pilot's far-field radius in blocks (default 32 = two chunks); clamped to 8..64. */
   public void setViewRadius(final int blocks) {
      this.viewRadius = Math.max(8, Math.min(64, blocks));
      this.farField = null;
   }

   /** The pilot's far-field radius in blocks. */
   public int viewRadius() {
      return this.viewRadius;
   }

   /** Whether the neural planning strategy is currently enabled. */
   public boolean neuralEnabled() {
      return this.brainOn;
   }

   /** The cell-category price table the grid search currently uses. */
   public PathCosts costs() {
      return this.costs;
   }

   /**
    * Replaces the price table (null resets to {@link PathCosts#DEFAULT}). Applies to the next plan, so it
    * can be tuned while a trip is running - the way different mobs walk with their own preferences.
    */
   public void setCosts(final PathCosts costs) {
      this.costs = costs == null ? PathCosts.DEFAULT : costs;
   }

   // ==================== requests (any thread) ====================

   /** Applies a {@code goto ...} command line on the next tick. */
   public void enqueueCommand(final List<String> args) {
      this.enqueue(new Request(RequestKind.COMMAND, 0, 0, 0, true, args.toArray(new String[0])));
   }

   /** Walks to a cell; {@code dig} allows breaking through what is in the way. */
   public void requestWalk(final int x, final int y, final int z, final boolean dig) {
      this.enqueue(new Request(RequestKind.WALK, x, y, z, dig, new String[0]));
   }

   /** Flies to a point with the elytra. */
   public void requestFly(final int x, final int y, final int z) {
      this.enqueue(new Request(RequestKind.FLY, x, y, z, false, new String[0]));
   }

   /** Rides the nearest vehicle to a point. */
   public void requestRide(final int x, final int y, final int z) {
      this.enqueue(new Request(RequestKind.RIDE, x, y, z, false, new String[0]));
   }

   /** Ends the trip and releases the keys on the next tick. */
   public void requestStop() {
      this.enqueue(new Request(RequestKind.STOP, 0, 0, 0, false, new String[0]));
   }

   private void enqueue(final Request request) {
      synchronized (this.inbox) {
         // Only the newest request matters: queueing two trips would just fight over the keys.
         this.inbox.clear();
         this.inbox.addLast(request);
      }
   }

   // ==================== published state (any thread) ====================

   public Mode mode() {
      return this.mode;
   }

   public boolean navigating() {
      return this.mode == Mode.WALK || this.mode == Mode.FLY || this.mode == Mode.RIDE;
   }

   public int targetX() {
      return this.goalX;
   }

   public int targetY() {
      return this.goalY;
   }

   public int targetZ() {
      return this.goalZ;
   }

   /** Steps left on a walk; zero for the travel modes, which have no grid route. */
   public int remainingSteps() {
      return this.mode == Mode.WALK ? Math.max(0, this.route.size() - this.cursor) : 0;
   }

   /** Language-neutral one-line description, for plugins that render their own status. */
   public String statusText() {
      String goal = this.goalX + ", " + this.goalY + ", " + this.goalZ;

      return switch (this.mode) {
         case WALK -> "walk " + this.cursor + "/" + this.route.size() + " to " + goal
            + " (" + this.elapsed + " ticks, " + this.searches + " replan)";
         case FLY -> "fly to " + goal + " (" + this.elapsed + " ticks, " + this.glideStage.name().toLowerCase(Locale.ROOT) + ")";
         case RIDE -> "ride to " + goal + " (" + this.elapsed + " ticks)";
         case WAITING -> "waiting for the ground";
         default -> "idle" + (this.detail.isEmpty() ? "" : " (" + this.detail + ")");
      };
   }

   // ==================== tick (client thread) ====================

   /** One tick of whatever the navigator is doing; {@code player} is a snapshot of this tick. */
   public void tick(final BotPlayer player, final boolean connected) {
      this.consumeInbox(player, connected);

      if (this.mode == Mode.IDLE) {
         return;
      }

      try {
         this.drive(player, connected);
      } catch (RuntimeException failure) {
         // This runs inside the patched tick loop: an exception here would unwind it and disconnect the
         // bot. A broken trip has to end the trip, not the session.
         this.abort("nav.error");
      }
   }

   private void consumeInbox(final BotPlayer player, final boolean connected) {
      Request request;

      synchronized (this.inbox) {
         request = this.inbox.pollFirst();
      }

      if (request == null) {
         return;
      }

      if (player == null || !connected) {
         this.output.error("nav.no_world");
         return;
      }

      switch (request.kind()) {
         case STOP -> {
            this.abort("nav.stop_requested");
         }
         case WALK -> this.startWalk(player, request.x(), request.y(), request.z(), request.dig());
         case FLY -> this.startGlide(player, request.x(), request.y(), request.z());
         case RIDE -> this.startRide(player, request.x(), request.y(), request.z());
         case COMMAND -> this.runCommand(request.tokens(), player);
      }
   }

   private void drive(final BotPlayer player, final boolean connected) {
      if (player == null || !connected) {
         this.abort("nav.lost");
         return;
      }

      if (player.dead()) {
         this.abort("nav.died");
         return;
      }

      if (this.mode == Mode.WAITING) {
         this.awaitFooting(player);
         return;
      }

      if (this.mode == Mode.WALK) {
         if (this.driveMode == DriveMode.NEURAL) {
            this.neuralDrive(player);
         } else {
            this.followRoute(player);
         }
         return;
      }

      if (++this.elapsed > this.tickBudget) {
         this.abort("nav.timeout");
         return;
      }

      if (this.mode == Mode.FLY) {
         this.glide(player);
      } else if (this.mode == Mode.RIDE) {
         this.steer(player);
      }
   }

   // ==================== command parsing ====================

   private void runCommand(final String[] tokens, final BotPlayer player) {
      if (tokens.length == 0) {
         this.output.error("bot.usage", GotoCommand.FULL_USAGE);
         return;
      }

      String first = tokens[0].toLowerCase(Locale.ROOT);

      if ("stop".equals(first)) {
         this.abort("nav.stop_requested");
         return;
      }

      if ("status".equals(first)) {
         this.printStatus();
         return;
      }

      if ("neural".equals(first) || "nn".equals(first)) {
         this.brainCommand(tokens);
         return;
      }

      if ("mode".equals(first)) {
         this.preferenceCommand(tokens);
         return;
      }

      if ("drive".equals(first)) {
         this.driveCommand(tokens);
         return;
      }

      if ("help".equals(first) || "?".equals(first)) {
         for (String key : GotoCommand.HELP_KEYS) {
            this.output.line(key);
         }
         return;
      }

      RequestKind kind = RequestKind.WALK;
      int from = 0;

      if ("fly".equals(first) || "elytra".equals(first)) {
         kind = RequestKind.FLY;
         from = 1;
      } else if ("ride".equals(first) || "boat".equals(first) || "vehicle".equals(first)) {
         kind = RequestKind.RIDE;
         from = 1;
      }

      List<String> numbers = new ArrayList<>();
      boolean dig = true;
      this.autoPick = false;

      for (int i = from; i < tokens.length; i++) {
         String token = tokens[i];

         if ("nodig".equalsIgnoreCase(token)) {
            dig = false;
         } else if ("dig".equalsIgnoreCase(token)) {
            dig = true;
         } else if ("smart".equalsIgnoreCase(token)) {
            this.autoPick = true;
         } else {
            numbers.add(token);
         }
      }

      if (numbers.size() != 2 && numbers.size() != 3) {
         this.output.error("bot.usage", GotoCommand.FULL_USAGE);
         return;
      }

      int x;
      int y;
      int z;

      try {
         x = parseCoord(numbers.get(0), player.blockX());
         z = parseCoord(numbers.size() == 2 ? numbers.get(1) : numbers.get(2), player.blockZ());
         y = numbers.size() == 3 ? parseCoord(numbers.get(1), player.blockY()) : Integer.MIN_VALUE;
      } catch (NumberFormatException malformed) {
         this.output.error("bot.usage", GotoCommand.FULL_USAGE);
         return;
      }

      switch (kind) {
         case FLY -> this.startGlide(player, x, y == Integer.MIN_VALUE ? player.blockY() : y, z);
         case RIDE -> this.startRide(player, x, y == Integer.MIN_VALUE ? player.blockY() : y, z);
         default -> {
            int standY = y;

            if (standY == Integer.MIN_VALUE) {
               // Two coordinates: the height has to come from the column itself, and a column outside the
               // loaded chunks has none. Fall back to the body's own level and let the search clamp it.
               standY = this.world.isChunkLoaded(x, z) ? this.groundAt(x, z, player.blockY()) : player.blockY();

               if (standY == Integer.MIN_VALUE) {
                  standY = player.blockY();
               }
            }

            this.startWalk(player, x, standY, z, dig);
         }
      }
   }

   private void printStatus() {
      switch (this.mode) {
         case WALK -> this.output.line("nav.status_running", this.cursor, this.route.size(),
            at(this.goalX, this.goalY, this.goalZ), this.elapsed, this.searches,
            this.driveMode.name().toLowerCase(Locale.ROOT));
         case FLY -> this.output.line("nav.status_flying", at(this.goalX, this.goalY, this.goalZ), this.elapsed);
         case RIDE -> this.output.line("nav.status_riding", at(this.goalX, this.goalY, this.goalZ), this.elapsed);
         default -> this.output.line("nav.status_idle", this.detail.isEmpty() ? "-" : this.detail);
      }
   }

   /** {@code goto neural [on|off]}: inspect or toggle the neural planning strategy, persisting the choice. */
   private void brainCommand(final String[] tokens) {
      if (tokens.length == 1) {
         this.output.line("nav.neural_status", this.brainOn ? "on" : "off", this.thinker() == null ? "missing" : "loaded");
         return;
      }

      String argument = tokens[1].toLowerCase(Locale.ROOT);

      if ("record".equals(argument)) {
         this.loggingCommand(tokens);
         return;
      }

      if ("train".equals(argument)) {
         this.trainAsync();
         return;
      }

      boolean enable = "on".equals(argument) || "true".equals(argument);

      if (!enable && !"off".equals(argument) && !"false".equals(argument)) {
         this.output.error("bot.usage", GotoCommand.FULL_USAGE);
         return;
      }

      this.brainOn = enable;

      if (this.brainPersist != null) {
         this.brainPersist.accept(enable);
      }

      this.output.line(enable ? "nav.neural_on" : "nav.neural_off");
   }

   /** {@code goto mode [auto|fly|dig|move|ride]}: inspect or set the standing travel preference. */
   private void preferenceCommand(final String[] tokens) {
      if (tokens.length == 1) {
         this.output.line("nav.mode_status", this.preference.name().toLowerCase(Locale.ROOT));
         return;
      }

      String argument = tokens[1].toLowerCase(Locale.ROOT);
      Preference parsed;

      try {
         parsed = Preference.valueOf(argument.toUpperCase(Locale.ROOT));
      } catch (IllegalArgumentException unknown) {
         this.output.error("bot.usage", GotoCommand.FULL_USAGE);
         return;
      }

      this.preference = parsed;
      this.output.line("nav.mode_set", parsed.name().toLowerCase(Locale.ROOT));
   }

   /** {@code goto drive [rules|hybrid|neural]}: inspect or set how the walking keys are produced. */
   private void driveCommand(final String[] tokens) {
      if (tokens.length == 1) {
         this.output.line("nav.drive_status", this.driveMode.name().toLowerCase(Locale.ROOT),
            this.pilot() == null ? "missing" : "loaded");
         return;
      }

      DriveMode parsed = parseDrive(tokens[1]);
      if (!parsed.name().equalsIgnoreCase(tokens[1].trim())) {
         this.output.error("bot.usage", GotoCommand.FULL_USAGE);
         return;
      }

      this.driveMode = parsed;

      if (this.drivePersist != null) {
         this.drivePersist.accept(parsed.name().toLowerCase(Locale.ROOT));
      }

      this.output.line("nav.drive_set", parsed.name().toLowerCase(Locale.ROOT));
   }

   /** {@code goto neural record [on|off]}: inspect or toggle experience recording, persisting the choice. */
   private void loggingCommand(final String[] tokens) {
      if (tokens.length == 2) {
         this.output.line("nav.record_status", this.logging ? "on" : "off");
         return;
      }

      String argument = tokens[2].toLowerCase(Locale.ROOT);
      boolean enable = "on".equals(argument) || "true".equals(argument);

      if (!enable && !"off".equals(argument) && !"false".equals(argument)) {
         this.output.error("bot.usage", GotoCommand.FULL_USAGE);
         return;
      }

      this.logging = enable;

      if (this.loggingPersist != null) {
         this.loggingPersist.accept(enable);
      }

      this.output.line(enable ? "nav.record_on" : "nav.record_off");
   }

   /**
    * {@code goto neural train}: trains a new model from the recorded experience on a worker thread (the
    * command itself runs on the client thread, which must not stall for seconds), then hot-swaps it in.
    * The bundled model stays untouched; deleting the custom file rolls back to it.
    */
   private void trainAsync() {
      if (this.journalFile == null || this.modelFile == null) {
         this.output.error("nav.train_failed", "experience is not wired");
         return;
      }

      if (!this.journalFile.isFile()) {
         this.output.error("nav.train_failed", "no experience yet - enable it with 'goto neural record on' and navigate");
         return;
      }

      this.output.line("nav.train_started");
      java.io.File journal = this.journalFile;
      java.io.File model = this.modelFile;

      Thread worker = new Thread(() -> {
         try {
            NavModelTrainer.TrainReport report = NavModelTrainer.trainFromExperience(journal.toPath(), model.toPath());
            // Hot-swap: the next thinkerDecision reloads, now preferring the freshly trained file.
            this.thinker = null;
            this.thinkerLoaded = false;
            this.output.line("nav.train_done", report.samples(),
               String.format(Locale.ROOT, "%.3f", report.trainAccuracy()),
               String.format(Locale.ROOT, "%.3f", report.devAccuracy()), model.getName());
         } catch (Exception e) {
            this.output.error("nav.train_failed", String.valueOf(e.getMessage()));
         }

         // The driving pilot trains from the T lines of the same log; too few recorded ticks is a skip,
         // not a failure of the strategy training above.
         if (this.pilotModelFile != null) {
            try {
               NavPilotTrainer.TrainReport report = NavPilotTrainer.trainFromExperience(journal.toPath(), this.pilotModelFile.toPath());
               this.pilot = null;
               this.pilotLoaded = false;
               this.output.line("nav.pilot_train_done", report.samples(),
                  String.format(Locale.ROOT, "%.3f", report.trainAccuracy()),
                  String.format(Locale.ROOT, "%.3f", report.devAccuracy()), this.pilotModelFile.getName());
            } catch (Exception e) {
               this.output.line("nav.pilot_train_skipped", String.valueOf(e.getMessage()));
            }
         }
      }, "Nav model training");
      worker.setDaemon(true);
      worker.start();
   }

   /** The active brain (custom model first, bundled as fallback), loaded once; missing means NORMAL. */
   private NavBrain thinker() {
      if (!this.thinkerLoaded) {
         this.thinkerLoaded = true;
         this.thinker = NavBrain.load(this.modelFile);

         if (this.thinker == null && this.output != null) {
            this.output.error("nav.neural_missing");
         }
      }

      return this.thinker;
   }

   /**
    * The brain's strategy for the next plan. Distances are measured to the REAL target, not to the clamped
    * goal of this leg: a long trip is exactly the case where each leg looks short, and "wide" would never
    * fire if the features described only the leg.
    */
   private NavBrain.Decision thinkerDecision(final BotPlayer player, final String stage) {
      NavBrain thinker = this.thinker();

      if (thinker == null) {
         return NavBrain.Decision.NORMAL;
      }

      NavBrain.Situation observed = this.observe(player);
      NavBrain.Decision decision = thinker.decide(observed);

      // Only recorded while navigation.record is on: the exact feature vector plus the decision, tied to the
      // trip id so the outcome line written at the end can be joined back to it by the trainer.
      this.logDecision(stage, decision.name().toLowerCase(Locale.ROOT), observed);
      return decision;
   }

   /** The observations every decision (neural, or a rule-based one being logged) is made from. */
   private NavBrain.Situation observe(final BotPlayer player) {
      double[] terrain = this.scanSurroundings(player);
      double[] corridor = this.scanCorridor(player);
      return new NavBrain.Situation(
         Math.hypot(this.goalX - player.blockX(), this.goalZ - player.blockZ()),
         Math.abs(this.goalY - player.blockY()),
         !this.world.isChunkLoaded(this.goalX, this.goalZ),
         this.searches,
         terrain[0],
         terrain[1],
         terrain[2],
         this.failures,
         this.options.allowDig(),
         this.route.size(),
         player.elytraEquipped(),
         this.controls.hasVehicleNearby(SADDLE_RANGE),
         corridor[0],
         corridor[1],
         corridor[2],
         corridor[3],
         corridor[4],
         corridor[5],
         this.goalY - player.blockY(),
         terrain[3]
      );
   }

   /** Logs one decision with its features, while navigation.record is on. */
   private void logDecision(final String stage, final String label, final NavBrain.Situation observed) {
      if (!this.logging || this.journal == null) {
         return;
      }

      this.journal.decision(this.tripSeq, stage, label, NavBrain.features(observed));
      this.tripLogged = true;
   }

   /**
    * Rule-based decisions are logged too when the brain is off, so 'record' works on its own; with the brain
    * on, thinkerDecision already logged them.
    */
   private void logRuleDecision(final BotPlayer player, final String stage, final String label) {
      if (!this.brainOn) {
         this.logDecision(stage, label, this.observe(player));
      }
   }

   /**
    * The road ahead: a three-wide corridor toward the real target, sampled every two blocks up to 24 out.
    * Returns {standable, water, hazard, rise, blocked, digTicks}: the three fractions, the largest
    * ground-height step between sample points (what tells hills from plains), the fraction of cells that
    * are neither standable nor water (what has to be dug or walked around), and the average mining price
    * of those blocked cells (what tells a dirt slope from solid rock). A fully unloaded corridor answers
    * neutral values. This is what lets the brain tell a river crossing apart from a dry plain - and a
    * jagged ridge apart from both - before committing to a means of travel.
    */
   private double[] scanCorridor(final BotPlayer player) {
      double dx = this.goalX - player.x();
      double dz = this.goalZ - player.z();
      double length = Math.hypot(dx, dz);

      if (length < 2.0) {
         return new double[]{0.5, 0.0, 0.0, 0.0, 0.0, 0.0};
      }

      double ux = dx / length;
      double uz = dz / length;
      int total = 0;
      int standable = 0;
      int water = 0;
      int hazard = 0;
      int blocked = 0;
      long digTotal = 0;
      int digCount = 0;
      int previousGround = Integer.MIN_VALUE;
      int rise = 0;

      for (int ahead = 2; ahead <= 24; ahead += 2) {
         for (int off = -1; off <= 1; off++) {
            int x = (int) Math.floor(player.x() + ux * ahead - uz * off);
            int z = (int) Math.floor(player.z() + uz * ahead + ux * off);

            if (!this.world.isChunkLoaded(x, z)) {
               continue;
            }

            for (int dy = -1; dy <= 1; dy++) {
               int y = player.blockY() + dy;
               total++;
               boolean standableHere = Pathfinder.standable(this.world, x, y, z);
               boolean waterHere = this.world.isWater(x, y, z);

               if (standableHere) {
                  standable++;
               }
               if (waterHere) {
                  water++;
               }
               if (this.world.isHazard(x, y, z)) {
                  hazard++;
               }

               if (!standableHere && !waterHere) {
                  blocked++;
                  // Mining price only for cells that are realistically breakable; hazard cells (lava is
                  // technically "breakable" with a huge hardness) would poison the average otherwise.
                  if (!this.world.isHazard(x, y, z)) {
                     int ticks = this.controls.digTicks(x, y, z);
                     if (ticks >= 0 && ticks <= 500) {
                        digTotal += ticks;
                        digCount++;
                     }
                  }
               }
            }
         }

         // Ground height along the centre line: the elevation profile of the road ahead.
         int ground = this.corridorGround(player, ux, uz, ahead);
         if (ground != Integer.MIN_VALUE) {
            if (previousGround != Integer.MIN_VALUE) {
               rise = Math.max(rise, Math.abs(ground - previousGround));
            }
            previousGround = ground;
         }
      }

      if (total == 0) {
         return new double[]{0.5, 0.0, 0.0, 0.0, 0.0, 0.0};
      }

      return new double[]{
         (double) standable / total,
         (double) water / total,
         (double) hazard / total,
         rise,
         (double) blocked / total,
         digCount == 0 ? 0.0 : (double) digTotal / digCount
      };
   }

   /** Ground height of one corridor centre column: the standable cell nearest the body's own level. */
   private int corridorGround(final BotPlayer player, final double ux, final double uz, final int ahead) {
      int x = (int) Math.floor(player.x() + ux * ahead);
      int z = (int) Math.floor(player.z() + uz * ahead);

      if (!this.world.isChunkLoaded(x, z)) {
         return Integer.MIN_VALUE;
      }

      for (int dy = 0; dy <= 3; dy++) {
         if (Pathfinder.standable(this.world, x, player.blockY() + dy, z)) {
            return player.blockY() + dy;
         }

         if (dy > 0 && Pathfinder.standable(this.world, x, player.blockY() - dy, z)) {
            return player.blockY() - dy;
         }
      }

      return Integer.MIN_VALUE;
   }

   /** The brain's choice applied: options to plan with, a bore shortcut, or null when the trip switched mode or stopped. */
   private record Choice(Pathfinder.Options options, boolean bore) {
   }

   /**
    * One neural decision, executed against the existing modes: FLY/RIDE hand the trip to the elytra or the
    * vehicle code (only when the means actually exists, otherwise the walk proceeds), SWIM keeps the walk
    * but commits to water, WIDE/DIG adjust the search, TUNNEL skips it, STOP ends the trip.
    */
   private Choice thinkerChoice(final BotPlayer player) {
      NavBrain.Decision decision = this.thinkerDecision(player, "plan");

      switch (decision) {
         case STOP -> {
            this.abort("nav.neural_stop");
            return null;
         }
         case FLY -> {
            if (this.preference != Preference.MOVE && this.preference != Preference.DIG && player.elytraEquipped()) {
               this.startGlide(player, this.goalX, this.goalY, this.goalZ);
               return null;
            }
         }
         case RIDE -> {
            if (this.preference != Preference.MOVE && this.preference != Preference.DIG && this.controls.hasVehicleNearby(SADDLE_RANGE)) {
               this.startRide(player, this.goalX, this.goalY, this.goalZ);
               return null;
            }
         }
         case WIDE -> {
            return new Choice(wideSearch(this.options), false);
         }
         case DIG -> {
            return new Choice(mineSearch(this.options), false);
         }
         case SWIM -> {
            return new Choice(swimSearch(this.options), false);
         }
         case TUNNEL -> {
            if (this.options.allowDig()) {
               return new Choice(this.options, true);
            }
         }
         default -> {
            // NORMAL, or a means of travel that is not actually available: walk with the requested options.
         }
      }

      return new Choice(this.preference == Preference.DIG ? mineSearch(this.options) : this.options, false);
   }

   /**
    * {openness, hazardRatio, waterRatio, roughness} over the 17x5x17 neighbourhood, read from the terrain
    * cache. Roughness is the spread between the four horizontal quadrants' openness: a flat plain and a
    * shattered cave system can share the same average, but their quadrants disagree wildly only in one of
    * them.
    */
   private double[] scanSurroundings(final BotPlayer player) {
      int total = 0;
      int standable = 0;
      int hazard = 0;
      int water = 0;
      int[] quadrantTotal = new int[4];
      int[] quadrantOpen = new int[4];

      for (int dx = -8; dx <= 8; dx++) {
         for (int dz = -8; dz <= 8; dz++) {
            int x = player.blockX() + dx;
            int z = player.blockZ() + dz;

            if (!this.world.isChunkLoaded(x, z)) {
               continue;
            }

            int quadrant = (dx >= 0 ? 1 : 0) + (dz >= 0 ? 2 : 0);

            for (int dy = -2; dy <= 2; dy++) {
               int y = player.blockY() + dy;
               total++;
               quadrantTotal[quadrant]++;

               if (Pathfinder.standable(this.world, x, y, z)) {
                  standable++;
                  quadrantOpen[quadrant]++;
               }
               if (this.world.isHazard(x, y, z)) {
                  hazard++;
               }
               if (this.world.isWater(x, y, z)) {
                  water++;
               }
            }
         }
      }

      if (total == 0) {
         return new double[]{0.5, 0.0, 0.0, 0.0};
      }

      double low = 1.0;
      double high = 0.0;

      for (int q = 0; q < 4; q++) {
         if (quadrantTotal[q] == 0) {
            continue;
         }

         double openness = (double) quadrantOpen[q] / quadrantTotal[q];
         low = Math.min(low, openness);
         high = Math.max(high, openness);
      }

      return new double[]{
         (double) standable / total,
         (double) hazard / total,
         (double) water / total,
         high >= low ? high - low : 0.0
      };
   }

   /** A wider, more patient search for long open ground: fewer, longer legs per trip. */
   private static Pathfinder.Options wideSearch(final Pathfinder.Options base) {
      return new Pathfinder.Options(base.maxNodes() * 4, base.maxDrop(), base.maxWaterFall(), base.maxDigTicks(),
         base.allowDig(), base.allowSwim(), base.allowClimb(), base.maxRadius() * 2, base.maxRise());
   }

   /** Mining with more patience: slower blocks become worth breaking when the terrain is broken. */
   private static Pathfinder.Options mineSearch(final Pathfinder.Options base) {
      return new Pathfinder.Options(base.maxNodes(), base.maxDrop(), base.maxWaterFall(), base.maxDigTicks() * 2,
         base.allowDig(), base.allowSwim(), base.allowClimb(), base.maxRadius(), base.maxRise());
   }

   /** Committing to water: swimming stays on, and a deeper fall is acceptable when it lands in water. */
   private static Pathfinder.Options swimSearch(final Pathfinder.Options base) {
      return new Pathfinder.Options(base.maxNodes(), base.maxDrop(), Math.max(base.maxWaterFall(), 48),
         base.maxDigTicks(), base.allowDig(), true, base.allowClimb(), base.maxRadius(), base.maxRise());
   }

   /**
    * The last word before "no route from here any more": with the neural planner on, a failed leg is not
    * abandoned until the brain has decided once more, this time with the failure in its features. It may
    * switch means (elytra, a vehicle) or retry the grid with different options (wide / dig / swim). A rescue
    * search that also fails is not rescued again, and NORMAL/TUNNEL/STOP mean there is nothing new to try.
    */
   private boolean thinkerRescue(final BotPlayer player) {
      if (!this.brainOn || this.thinker() == null) {
         return false;
      }

      NavBrain.Decision decision = this.thinkerDecision(player, "rescue");

      switch (decision) {
         case FLY -> {
            if (player.elytraEquipped()) {
               this.output.line("nav.neural_rescue", "fly", "-");
               this.startGlide(player, this.goalX, this.goalY, this.goalZ);
               return true;
            }
         }
         case RIDE -> {
            if (this.controls.hasVehicleNearby(SADDLE_RANGE)) {
               this.output.line("nav.neural_rescue", "ride", "-");
               this.startRide(player, this.goalX, this.goalY, this.goalZ);
               return true;
            }
         }
         case WIDE, DIG, SWIM -> {
            Pathfinder.Options preset = switch (decision) {
               case WIDE -> wideSearch(this.options);
               case DIG -> mineSearch(this.options);
               default -> swimSearch(this.options);
            };
            int[] goal = this.horizon(player);
            Pathfinder.Result found = Pathfinder.find(
               this.world,
               player.blockX(), player.blockY(), player.blockZ(),
               goal[0], goal[1], goal[2],
               preset,
               this.costs,
               this.detours,
               (world, x, y, z) -> this.controls.digTicks(x, y, z)
            );

            if (found.found()) {
               this.route = found.steps();
               this.cursor = 0;
               this.pointTicks = 0;
               this.idleCount = 0;
               this.hopChain = 0;
               this.failures = 0;
               // The rescue starts a fresh failure budget: it is a new approach, not more of the same one.
               this.searches = 0;
               this.detail = "neural";
               this.mode = Mode.WALK;
               this.output.line("nav.neural_rescue", decision.name().toLowerCase(Locale.ROOT), this.route.size());
               return true;
            }
         }
         default -> {
            // Nothing new to try.
         }
      }

      return false;
   }

   // ==================== starting a trip ====================

   private void startWalk(final BotPlayer player, final int x, final int y0, final int z, final boolean dig) {
      if (!player.onGround()) {
         // Creative flight, or a fall in progress: the feet are nowhere near the route, and the height in the
         // request came from mid-air. Resolve the ground once the body is actually standing on it.
         this.goalX = x;
         this.goalY = y0;
         this.goalZ = z;
         this.options = this.baseOptions(dig);
         this.openTrip();
         this.mode = Mode.WAITING;
         this.output.line("nav.airborne");
         return;
      }

      int y = y0;

      // A destination outside the loaded chunks has no ground to snap to: keep the requested height and let
      // the search aim at the edge of the loaded area instead of refusing the request.
      if (this.world.isChunkLoaded(x, z) && !Pathfinder.standable(this.world, x, y, z)) {
         int adjusted = this.groundAt(x, z, y);

         if (adjusted == Integer.MIN_VALUE) {
            // The height may have come from an airborne body: search around the ground the bot is on.
            adjusted = this.groundAt(x, z, player.blockY());
         }

         if (adjusted == Integer.MIN_VALUE) {
            this.output.error("nav.no_target", at(x, y, z));
            return;
         }

         this.output.line("nav.target_adjusted", at(x, y, z), at(x, adjusted, z));
         y = adjusted;
      }

      if (player.blockX() == x && player.blockY() == y && player.blockZ() == z) {
         this.output.line("nav.already_there", at(x, y, z));
         return;
      }

      // Standing preference first: FLY/RIDE jump straight to their mode when the means exists, DIG forces
      // mining (and with it block placement), MOVE suppresses every escalation below.
      if (this.preference == Preference.FLY && player.elytraEquipped()) {
         this.startGlide(player, x, y, z);
         return;
      }

      if (this.preference == Preference.RIDE && this.controls.hasVehicleNearby(SADDLE_RANGE)) {
         this.startRide(player, x, y, z);
         return;
      }

      // Smart mode chooses the means by distance up front, rather than waiting for the walk to fail: the
      // elytra for a long trip, a vehicle for a medium one, walking otherwise. Each still falls back to the
      // next when it cannot start (no elytra, nothing to ride).
      if (this.autoPick) {
         int span = Math.abs(x - player.blockX()) + Math.abs(z - player.blockZ()) + Math.abs(y - player.blockY());

         if (span > 96 && player.elytraEquipped()) {
            this.startGlide(player, x, y, z);
            return;
         }

         if (span > 32 && this.controls.hasVehicleNearby(SADDLE_RANGE)) {
            this.startRide(player, x, y, z);
            return;
         }
      }

      this.options = this.baseOptions(dig || this.preference == Preference.DIG);

      if (this.preference == Preference.DIG) {
         // Dig-first: slower blocks are worth mining, and the follower may place blocks to bridge gaps.
         this.options = mineSearch(this.options);
      }

      this.goalX = x;
      this.goalY = y;
      this.goalZ = z;
      this.openTrip();
      this.mode = Mode.WALK;
      this.beginDriving(player);
   }

   /** Routes a fresh walk to the grid planner or to the pure-neural driver, per the driving mode. */
   private void beginDriving(final BotPlayer player) {
      if (this.driveMode == DriveMode.NEURAL) {
         this.startNeural(player);
      } else {
         this.plot(player, true);
      }
   }

   private void startGlide(final BotPlayer player, final int x, final int y, final int z) {
      // The elytra may only be in the backpack: shift-click it into the chest slot first, then let the flight
      // phase wait for the server to confirm instead of refusing the request.
      if (!player.elytraEquipped() && !this.controls.ensureElytraEquipped()) {
         this.output.error("nav.no_elytra");
         return;
      }

      this.goalX = x;
      this.goalY = y;
      this.goalZ = z;
      this.approachX = x;
      this.approachY = y;
      this.approachZ = z;
      this.siteLocked = false;
      if (this.world.isChunkLoaded(x, z) && !this.pickTouchdown()) {
         this.output.error("nav.no_landing");
         return;
      }

      this.openTrip();
      this.tickBudget = VOYAGE_TICKS;
      this.glideStage = GlideStage.OPEN;
      this.cruiseY = 0.0;
      this.climbTo = Math.max(player.y() + 24.0, y + 30.0);
      this.rocketTimer = 0;
      this.mode = Mode.FLY;
      this.controls.releaseAll();
   }

   private void startRide(final BotPlayer player, final int x, final int y, final int z) {
      // The vehicle search lives in the controls facade, which is the layer that may touch entities.
      this.controls.releaseAll();

      this.goalX = x;
      this.goalY = y;
      this.goalZ = z;
      this.boatPreferred = this.tripNeedsWater(player);

      if (!this.controls.hasVehicleNearby(SADDLE_RANGE)) {
         this.output.error("nav.no_vehicle", (int) SADDLE_RANGE);
         return;
      }

      this.openTrip();
      this.tickBudget = VOYAGE_TICKS;
      this.saddleStage = SaddleStage.BOARD;
      this.mode = Mode.RIDE;
      this.output.line("nav.ride_started", at(x, y, z));
   }

   /**
    * Whether the trip really needs water: the grid route is searched once and its swim steps counted. One
    * puddle is not a reason to fetch a boat - walking a shallow stream is fine - but a crossing is.
    */
   private boolean tripNeedsWater(final BotPlayer player) {
      if (!player.onGround()) {
         return player.inWater();
      }

      Pathfinder.Result found = Pathfinder.find(
         this.world, player.blockX(), player.blockY(), player.blockZ(),
         this.goalX, this.goalY, this.goalZ,
         this.baseOptions(false), this.costs, null,
         (world, x, y, z) -> this.controls.digTicks(x, y, z)
      );

      if (!found.found()) {
         return player.inWater();
      }

      int swim = 0;

      for (Pathfinder.Step step : found.steps()) {
         if (step.kind() == Pathfinder.StepKind.SWIM) {
            swim++;
         }
      }

      return swim > 2;
   }

   private Pathfinder.Options baseOptions(final boolean dig) {
      Pathfinder.Options base = Pathfinder.Options.DEFAULT;
      return new Pathfinder.Options(base.maxNodes(), base.maxDrop(), base.maxWaterFall(), base.maxDigTicks(),
         dig, base.allowSwim(), base.allowClimb(), base.maxRadius(), base.maxRise());
   }

   private void openTrip() {
      // Switching means (a failed walk escalating to fly/ride) ends the previous trip too: write its outcome
      // before the new id is issued, or its decisions would sit in the log with no outcome at all.
      this.logOutcome("switched");
      this.controls.cancelBreak();
      this.controls.releaseAll();
      this.begunAt = System.currentTimeMillis();
      this.route = List.of();
      this.cursor = 0;
      this.elapsed = 0;
      this.pointTicks = 0;
      this.idleCount = 0;
      this.hopChain = 0;
      this.searches = 0;
      this.failures = 0;
      this.airTicks = 0;
      this.saddleTicks = 0;
      this.exitTicks = 0;
      this.detours.clear();
      // A new trip starts with an empty memory and a stale far field; both belong to the previous route.
      java.util.Arrays.fill(this.memory, 0.0);
      this.lastTickX = Double.NaN;
      this.lastTickZ = Double.NaN;
      this.farField = null;
      this.detail = "";
      this.tripSeq++;
      this.tripLogged = false;
   }

   // ==================== walking ====================

   private void awaitFooting(final BotPlayer player) {
      if (++this.airTicks > FOOTING_TICKS) {
         this.abort("nav.never_landed");
         return;
      }

      this.controls.releaseAll();

      // Creative flight is why a request can arrive airborne at all: clearing the flag lets gravity do the
      // waiting, instead of hovering until the budget runs out.
      this.controls.clearFlight();

      if (!player.onGround() && !player.inWater()) {
         return;
      }

      this.mode = Mode.IDLE;
      int adjusted = this.groundAt(this.goalX, this.goalZ, this.goalY);
      if (adjusted == Integer.MIN_VALUE) {
         adjusted = this.groundAt(this.goalX, this.goalZ, player.blockY());
      }

      if (adjusted == Integer.MIN_VALUE) {
         // Nothing to snap to (the destination is outside the loaded range, or a bottomless column): keep the
         // body's own level and let the search aim at the edge of what is loaded instead of refusing.
         adjusted = player.blockY();
      }

      if (adjusted != this.goalY) {
         this.output.line("nav.target_adjusted", at(this.goalX, this.goalY, this.goalZ),
            at(this.goalX, adjusted, this.goalZ));
         this.goalY = adjusted;
      }

      this.mode = Mode.WALK;
      this.beginDriving(player);
   }

   private void followRoute(final BotPlayer player) {
      if (++this.elapsed > this.tickBudget) {
         this.abort("nav.timeout");
         return;
      }

      // A step-up presses jump, and in creative that same key is the ascend key: leaving flight on turns one
      // hop into a take-off. Cleared every tick, because the flag never stays off on its own.
      this.controls.clearFlight();

      // A long walk outlives the terrain: dropping the cache makes every query below read the live chunk
      // again, which is what keeps the standability checks honest (BotWorld only forgets on request).
      if (this.elapsed % TERRAIN_REFRESH == 0) {
         this.world.clear();
      }

      this.overrun(player);

      if (this.cursor >= this.route.size()) {
         // A best-effort route ends short of the goal when the search budget ran out; carrying on from there
         // is what turns a long trip into progress instead of a failure.
         Pathfinder.Step last = this.route.isEmpty() ? null : this.route.get(this.route.size() - 1);
         boolean atGoal = last != null && last.x() == this.goalX && last.y() == this.goalY && last.z() == this.goalZ;

         if (!atGoal) {
            this.replot(player, "continue");
            return;
         }

         this.complete();
         return;
      }

      Pathfinder.Step step = this.route.get(this.cursor);

      if (++this.pointTicks > allowance(step)) {
         this.replot(player, "timeout");
         return;
      }

      this.controls.releaseAll();

      if (step.kind() == Pathfinder.StepKind.DIG || step.kind() == Pathfinder.StepKind.DIG_DOWN) {
         this.mine(player, step);
         return;
      }

      // The route was computed on cached terrain, and this is the tick it is actually walked into. A block
      // that appeared since (falling gravel, another player, a chunk refresh) is cleared out of the way
      // first, instead of throwing the whole route away.
      if (!Pathfinder.standable(this.world, step.x(), step.y(), step.z())
         && step.kind() != Pathfinder.StepKind.SWIM && step.kind() != Pathfinder.StepKind.CLIMB) {
         int feet = this.world.flags(step.x(), step.y(), step.z());
         int head = this.world.flags(step.x(), step.y() + 1, step.z());
         boolean feetBlocked = (feet & BotWorld.PASSABLE) == 0
            && this.controls.digTicks(step.x(), step.y(), step.z()) >= 0;
         boolean headBlocked = (feet & BotWorld.PASSABLE) != 0 && (head & BotWorld.PASSABLE) == 0
            && this.controls.digTicks(step.x(), step.y() + 1, step.z()) >= 0;

         if (feetBlocked) {
            this.controls.aimAt(step.x() + 0.5, step.y() + 0.5, step.z() + 0.5, 45.0F);
            this.controls.breakStep(step.x(), step.y(), step.z());
            return;
         }

         if (headBlocked) {
            this.controls.aimAt(step.x() + 0.5, step.y() + 1.5, step.z() + 0.5, 45.0F);
            this.controls.breakStep(step.x(), step.y() + 1, step.z());
            return;
         }

         this.replot(player, "terrain");
         return;
      }

      // A gap under the waypoint: nothing to stand on, no water to land in. Lay the floor before stepping.
      if ((step.kind() == Pathfinder.StepKind.WALK || step.kind() == Pathfinder.StepKind.STEP_UP)
         && (this.world.flags(step.x(), step.y() - 1, step.z()) & BotWorld.FLOOR) == 0
         && !this.world.isWater(step.x(), step.y() - 1, step.z())
         && this.plank(player, step)) {
         return;
      }

      double centerX = step.x() + 0.5;
      double centerZ = step.z() + 0.5;
      double horizontal = Math.sqrt(sq(centerX - player.x()) + sq(centerZ - player.z()));
      double vertical = player.y() - step.y();

      if (horizontal < REACH && vertical > -0.9 && vertical < 1.6) {
         this.onward();
         return;
      }

      if (this.driveMode == DriveMode.HYBRID) {
         NavPilot.Action executed = this.pilotKeys(player, step, horizontal);
         this.rememberTick(player, executed, step.x(), step.z());
      } else {
         NavPilot.Action executed = this.ruleKeys(player, step, horizontal);
         this.logTick(player, step, executed);
         this.rememberTick(player, executed, step.x(), step.z());
      }

      this.stallWatch(player);
   }

   /**
    * The rule follower's key press for one waypoint, unchanged behaviour; returns the action it effectively
    * executed, which is the cloning label the experience log records.
    */
   private NavPilot.Action ruleKeys(final BotPlayer player, final Pathfinder.Step step, final double horizontal) {
      boolean soaked = player.inWater() || this.world.isWater(player.blockX(), player.blockY(), player.blockZ());
      boolean hanging = this.world.isClimbable(player.blockX(), player.blockY(), player.blockZ())
         || step.kind() == Pathfinder.StepKind.CLIMB;
      NavPilot.Action executed;

      if (soaked || step.kind() == Pathfinder.StepKind.SWIM) {
         // Rise to the waypoint's level instead of walking along the bottom, and sprint: the sprint key is
         // what keeps the vanilla swim state (and its speed) alive.
         if (player.y() < step.y() + 0.6) {
            this.controls.setJump(true);
            executed = NavPilot.Action.SPRINT_JUMP;
         } else {
            executed = NavPilot.Action.SPRINT;
         }

         this.controls.setSprint(true);
      } else if (hanging) {
         if (step.y() > player.blockY()) {
            this.controls.setJump(true);
            executed = NavPilot.Action.JUMP;
         } else if (step.y() < player.blockY()) {
            this.controls.setSneak(true);
            executed = NavPilot.Action.CLIMB_DOWN;
         } else {
            executed = NavPilot.Action.FORWARD;
         }
      } else if (step.kind() == Pathfinder.StepKind.PARKOUR) {
         // Sprint into the gap and jump late: momentum is what carries the body across, and jumping early
         // means landing in the hole that was supposed to be jumped over.
         this.controls.setSprint(true);

         if (horizontal < 2.6) {
            this.controls.setJump(true);
            executed = NavPilot.Action.SPRINT_JUMP;
         } else {
            executed = NavPilot.Action.SPRINT;
         }
      } else if (this.hopDue(player, step)) {
         this.controls.setJump(true);
         executed = NavPilot.Action.JUMP;
      } else {
         executed = NavPilot.Action.FORWARD;
      }

      double centerX = step.x() + 0.5;
      double centerZ = step.z() + 0.5;
      boolean aimed = this.controls.aimAt(centerX, player.y() + player.eyeHeight(), centerZ, 32.0F);

      // A water waypoint is walked into even without a perfect aim: waiting on the bank for the crosshair to
      // line up is exactly where the bot used to stop instead of swimming.
      if (aimed || horizontal < 1.2 || this.world.isWater(step.x(), step.y(), step.z())) {
         this.controls.setForward(true);
      } else {
         executed = NavPilot.Action.ALIGN;
      }

      if (aimed && !soaked && step.kind() == Pathfinder.StepKind.WALK && this.sprintSafe(player)) {
         this.controls.setSprint(true);
         if (executed == NavPilot.Action.FORWARD) {
            executed = NavPilot.Action.SPRINT;
         }
      }

      return executed;
   }

   /**
    * Hybrid driving: the pilot presses the keys for this waypoint, with two safety nets - a low-confidence
    * answer and an action that would enter a hazardous cell both hand the tick back to the rules.
    */
   private NavPilot.Action pilotKeys(final BotPlayer player, final Pathfinder.Step step, final double horizontal) {
      NavPilot pilot = this.pilot();

      if (pilot == null) {
         NavPilot.Action fallback = this.ruleKeys(player, step, horizontal);
         this.logTick(player, step, fallback);
         return fallback;
      }

      NavPilot.Observation observed = this.observePilot(player, step.x(), step.y(), step.z());
      NavPilot.Choice choice = pilot.decide(observed);

      if (choice.confidence() < PILOT_CONFIDENCE || this.pilotUnsafe(player, choice.action(), step)) {
         NavPilot.Action fallback = this.ruleKeys(player, step, horizontal);
         this.logTick(player, step, fallback);
         return fallback;
      }

      this.applyPilot(player, choice.action(), step.x(), step.y(), step.z());
      return choice.action();
   }

   /** Whether a moving action would carry the body into a hazardous cell on the way to the waypoint. */
   private boolean pilotUnsafe(final BotPlayer player, final NavPilot.Action action, final Pathfinder.Step step) {
      switch (action) {
         case FORWARD, SPRINT, JUMP, SPRINT_JUMP, SNEAK_FORWARD -> {
         }
         default -> {
            return false;
         }
      }

      int ax = Integer.signum(step.x() - player.blockX());
      int az = Integer.signum(step.z() - player.blockZ());

      if (ax != 0 && az != 0) {
         if (Math.abs(step.x() + 0.5 - player.x()) >= Math.abs(step.z() + 0.5 - player.z())) {
            az = 0;
         } else {
            ax = 0;
         }
      }

      if (ax == 0 && az == 0) {
         return false;
      }

      int x = player.blockX() + ax;
      int z = player.blockZ() + az;
      return this.world.isHazard(x, player.blockY(), z) || this.world.isHazard(x, player.blockY() - 1, z);
   }

   /** One cloning sample: what the rules saw and pressed, while navigation.record is on. */
   private void logTick(final BotPlayer player, final Pathfinder.Step step, final NavPilot.Action executed) {
      if (!this.logging || this.journal == null) {
         return;
      }

      this.journal.tick(this.tripSeq, executed.label(),
         NavPilot.features(this.observePilot(player, step.x(), step.y(), step.z())));
      this.tripLogged = true;
   }

   /**
    * Lays a floor for the waypoint: when it has no support underneath, a block is placed against the ground
    * below the feet (the nearest solid face) and the body only steps on once the block is there. Returns
    * false when the bot carries nothing placeable, so the caller falls through to its normal failure
    * handling instead of sneaking forever.
    */
   private boolean plank(final BotPlayer player, final Pathfinder.Step step) {
      int slot = this.controls.ensurePlaceableBlock();

      if (slot < 0) {
         return false;
      }

      int supportX = player.blockX();
      int supportY = player.blockY() - 1;
      int supportZ = player.blockZ();
      int dx = step.x() - supportX;
      int dz = step.z() - supportZ;

      int face = Math.abs(dx) >= Math.abs(dz)
         ? (dx > 0 ? BotControls.FACE_EAST : BotControls.FACE_WEST)
         : (dz > 0 ? BotControls.FACE_SOUTH : BotControls.FACE_NORTH);

      // Sneak while placing: the body must not walk off the ledge it is building from.
      this.controls.setSneak(true);
      this.controls.selectSlot(slot);
      this.controls.place(step.x(), step.y() - 1, step.z(), supportX, supportY, supportZ, face);
      return true;
   }

   private void mine(final BotPlayer player, final Pathfinder.Step step) {
      double dx = step.x() + 0.5 - player.x();
      double dz = step.z() + 0.5 - player.z();
      double horizontal = Math.sqrt(dx * dx + dz * dz);

      if (step.kind() == Pathfinder.StepKind.DIG && horizontal > MINE_REACH) {
         // Out of reach: close in on the cell first, without touching the mine.
         boolean aimed = this.controls.aimAt(step.x() + 0.5, player.y() + player.eyeHeight(), step.z() + 0.5, 32.0F);
         if (aimed || horizontal < 1.5) {
            this.controls.setForward(true);
         }

         return;
      }

      this.controls.aimAt(step.x() + 0.5, step.y() + 0.5, step.z() + 0.5, 45.0F);

      if (this.controls.breakStep(step.x(), step.y(), step.z())) {
         this.controls.cancelBreak();
         this.onward();
      }
   }

   /**
    * The goal clamped into loaded terrain: when the destination is outside what the client holds, the far
    * edge of the loaded area along the way becomes the goal instead, and the follower continues from there
    * when it arrives. That is what makes a multi-thousand-block {@code goto} work at all.
    */
   private int[] horizon(final BotPlayer player) {
      int spanX = this.goalX - player.blockX();
      int spanZ = this.goalZ - player.blockZ();
      int span = Math.max(Math.abs(spanX), Math.abs(spanZ));

      if (span == 0 || this.world.isChunkLoaded(this.goalX, this.goalZ)) {
         return new int[]{this.goalX, this.goalY, this.goalZ};
      }

      int bestX = player.blockX();
      int bestZ = player.blockZ();

      for (int ahead = 8; ahead <= span; ahead += 8) {
         int x = player.blockX() + (int) Math.round((double) spanX * ahead / span);
         int z = player.blockZ() + (int) Math.round((double) spanZ * ahead / span);

         if (!this.world.isChunkLoaded(x, z)) {
            break;
         }

         bestX = x;
         bestZ = z;
      }

      int y = this.groundAt(bestX, bestZ, player.blockY());

      return new int[]{bestX, y == Integer.MIN_VALUE ? player.blockY() : y, bestZ};
   }

   private void plot(final BotPlayer player, final boolean report) {
      this.world.clear();

      int[] goal = this.horizon(player);
      Pathfinder.Options preset = this.options;
      // TUNNEL skips the search entirely and lands in the same straight-bore fallback a failed search uses.
      boolean skipSearch = false;

      if (this.brainOn) {
         Choice choice = this.thinkerChoice(player);

         if (choice == null) {
            return;
         }

         preset = choice.options();
         skipSearch = choice.bore();
      }

      Pathfinder.Result found = skipSearch ? null : Pathfinder.find(
         this.world,
         player.blockX(), player.blockY(), player.blockZ(),
         goal[0], goal[1], goal[2],
         preset,
         this.costs,
         this.detours,
         (world, x, y, z) -> this.controls.digTicks(x, y, z)
      );

      if (found == null || !found.found()) {
         this.failures++;
         // Smart escalation: use whatever else can still get there, in order - elytra, vehicle, then the
         // straight bore. MOVE never leaves the ground, DIG goes straight to the bore.
         if (this.preference != Preference.MOVE && this.preference != Preference.DIG) {
            if (player.elytraEquipped() && Math.abs(this.goalY - player.blockY()) + Math.abs(this.goalX - player.blockX()) > 32) {
               this.logRuleDecision(player, "plan", "fly");
               this.startGlide(player, this.goalX, this.goalY, this.goalZ);
               return;
            }

            if (this.controls.hasVehicleNearby(SADDLE_RANGE) && Math.abs(this.goalX - player.blockX()) + Math.abs(this.goalZ - player.blockZ()) > 24) {
               this.logRuleDecision(player, "plan", "ride");
               this.startRide(player, this.goalX, this.goalY, this.goalZ);
               return;
            }
         }

         // Last resort: the search found nothing, so bore a straight line toward the target instead of
         // giving up. Only blocks the tool can actually break are accepted, and only inside loaded chunks.
         List<Pathfinder.Step> bore = this.bore(player);

         if (!bore.isEmpty()) {
            this.logRuleDecision(player, "plan", "tunnel");
            this.route = bore;
            this.cursor = 0;
            this.elapsed = 0;
            this.pointTicks = 0;
            this.idleCount = 0;
            this.anchorX = player.x();
            this.anchorZ = player.z();
            this.tickBudget = Math.max(240, bore.size() * 60);
            this.begunAt = System.currentTimeMillis();
            this.detail = "tunnel";
            this.mode = Mode.WALK;

            if (report) {
               this.output.line("nav.started", at(this.goalX, this.goalY, this.goalZ),
                  bore.size(), found == null ? 0 : found.visited(), found == null ? 0L : found.millis());
            }

            return;
         }

         if (this.thinkerRescue(player)) {
            return;
         }

         this.route = List.of();
         this.cursor = 0;
         this.mode = Mode.IDLE;
         // A TUNNEL decision skips the search, so there is no result to take the failure text from.
         String failure = found == null ? "tunnel" : found.failure();
         this.detail = failure;

         if (report) {
            this.output.error("nav.no_path", at(this.goalX, this.goalY, this.goalZ),
               found == null ? 0 : found.visited(), failure);
         }

         return;
      }

      this.logRuleDecision(player, "plan", "normal");
      this.route = found.steps();
      this.cursor = 0;
      this.elapsed = 0;
      this.failures = 0;
      this.pointTicks = 0;
      this.idleCount = 0;
      this.anchorX = player.x();
      this.anchorZ = player.z();
      this.tickBudget = Math.max(240, this.route.size() * 30);
      this.begunAt = System.currentTimeMillis();
      this.detail = "";
      this.mode = Mode.WALK;

      if (report) {
         this.output.line("nav.started", at(this.goalX, this.goalY, this.goalZ),
            this.route.size(), found.visited(), found.millis());
      }
   }

   /**
    * A straight bore toward the target, used only when the search finds no route at all: the horizontal
    * axis with the greater distance is cleared cell by cell at the current level. Unbreakable cells and
    * unloaded chunks end it - a fallback that digs forever is worse than a clean failure.
    */
   private List<Pathfinder.Step> bore(final BotPlayer player) {
      List<Pathfinder.Step> steps = new ArrayList<>();
      int x = player.blockX();
      int z = player.blockZ();
      int y = player.blockY();
      int guard = 0;

      while ((x != this.goalX || z != this.goalZ) && guard++ < 48) {
         if (Math.abs(this.goalX - x) >= Math.abs(this.goalZ - z)) {
            x += Integer.signum(this.goalX - x);
         } else {
            z += Integer.signum(this.goalZ - z);
         }

         if (!this.world.isChunkLoaded(x, z) || this.controls.digTicks(x, y, z) < 0) {
            break;
         }

         steps.add(new Pathfinder.Step(x, y, z, Pathfinder.StepKind.DIG));
      }

      return steps;
   }

   private void replot(final BotPlayer player, final String reason) {
      // "continue" is not a failure: a best-effort leg of a long trip ended short of the goal and the next
      // leg starts from here. Counting it against SEARCH_LIMIT used to kill every long trip after four legs.
      boolean continuing = "continue".equals(reason);

      if (!continuing) {
         this.searches++;

         if (this.searches > SEARCH_LIMIT) {
            if (this.thinkerRescue(player)) {
               return;
            }

            this.abort("nav.replan_failed");
            return;
         }
      }

      this.detours.merge(pack(player.blockX(), player.blockY(), player.blockZ()), DETOUR_COST, Double::sum);
      if (this.detours.size() > 64) {
         this.detours.clear();
      }

      // Same clamped goal as the first plan: a stuck leg of a long trip must continue in the next leg, not
      // end the whole trip with "no route from here any more".
      int[] goal = this.horizon(player);
      Pathfinder.Options preset = this.options;
      boolean skipSearch = false;

      if (this.brainOn) {
         Choice choice = this.thinkerChoice(player);

         if (choice == null) {
            return;
         }

         preset = choice.options();
         skipSearch = choice.bore();
      }

      Pathfinder.Result found = skipSearch ? null : Pathfinder.find(
         this.world,
         player.blockX(), player.blockY(), player.blockZ(),
         goal[0], goal[1], goal[2],
         preset,
         this.costs,
         this.detours,
         (world, x, y, z) -> this.controls.digTicks(x, y, z)
      );

      if (found == null || !found.found()) {
         this.failures++;
         // Same last resort as the first plan: bore a straight line rather than ending the trip. That is the
         // "no route -> make one" behaviour, and it is why a failed re-plan no longer stops the bot.
         List<Pathfinder.Step> bore = this.bore(player);

         if (!bore.isEmpty()) {
            this.logRuleDecision(player, "replan", "tunnel");
            this.route = bore;
            this.cursor = 0;
            this.pointTicks = 0;
            this.idleCount = 0;
            this.detail = "tunnel";
            this.mode = Mode.WALK;

            if (continuing) {
               this.elapsed = 0;
               this.tickBudget = Math.max(240, bore.size() * 60);
            }

            this.output.line("nav.replanned", reason, this.searches, bore.size());
            return;
         }

         if (this.thinkerRescue(player)) {
            return;
         }

         this.abort("nav.replan_failed");
         return;
      }

      this.logRuleDecision(player, "replan", "normal");
      this.route = found.steps();
      this.cursor = 0;
      this.failures = 0;
      this.pointTicks = 0;
      this.idleCount = 0;
      this.hopChain = 0;

      if (continuing) {
         // Each leg gets its own budget: the overall-timeout clock is for a trip that is not getting
         // anywhere, and a leg that was just completed is the opposite of that.
         this.elapsed = 0;
         this.tickBudget = Math.max(240, this.route.size() * 30);
      }

      this.output.line("nav.replanned", reason, this.searches, this.route.size());
   }

   // ==================== neural driving ====================

   /**
    * Starts a pure-neural walk: no grid route at all, the pilot drives straight at the goal. The budget
    * scales with the distance because there are no legs to re-time, and the watchdog starts fresh.
    */
   private void startNeural(final BotPlayer player) {
      this.route = List.of();
      this.cursor = 0;
      this.elapsed = 0;
      this.pointTicks = 0;
      this.idleCount = 0;
      double span = Math.hypot(this.goalX - player.blockX(), this.goalZ - player.blockZ());
      this.tickBudget = Math.max(1200, (int) (span * 40));
      this.neuralBestDist = Double.MAX_VALUE;
      this.neuralStallTicks = 0;
      this.detail = "neural";
      this.output.line("nav.neural_started", at(this.goalX, this.goalY, this.goalZ));
   }

   /** One tick of pure-neural driving: observe, decide, press; arrival and stall end the trip. */
   private void neuralDrive(final BotPlayer player) {
      if (++this.elapsed > this.tickBudget) {
         this.abort("nav.timeout");
         return;
      }

      // Same creative-flight guard as the rule follower: the jump key must not become an ascend key.
      this.controls.clearFlight();

      if (this.elapsed % TERRAIN_REFRESH == 0) {
         this.world.clear();
      }

      double centerX = this.goalX + 0.5;
      double centerZ = this.goalZ + 0.5;
      double horizontal = Math.sqrt(sq(centerX - player.x()) + sq(centerZ - player.z()));
      double vertical = player.y() - this.goalY;

      if (horizontal < REACH && vertical > -0.9 && vertical < 1.6) {
         this.complete();
         return;
      }

      // Watchdog: a pure pilot has no re-plans to rescue it, so a body that stops closing on the goal ends
      // the trip cleanly instead of pressing keys forever. Hybrid is the suggested way out.
      if (horizontal < this.neuralBestDist - NEURAL_PROGRESS) {
         this.neuralBestDist = horizontal;
         this.neuralStallTicks = 0;
      } else if (++this.neuralStallTicks > NEURAL_STALL_TICKS) {
         this.abort("nav.neural_stuck");
         return;
      }

      NavPilot pilot = this.pilot();

      if (pilot == null) {
         this.abort("nav.pilot_missing");
         return;
      }

      NavPilot.Choice choice = pilot.decide(this.observePilot(player, this.goalX, this.goalY, this.goalZ));
      this.applyPilot(player, choice.action(), this.goalX, this.goalY, this.goalZ);
      this.rememberTick(player, choice.action(), this.goalX, this.goalZ);
   }

   /** The active pilot (custom model first, bundled as fallback), loaded once; missing means no driving. */
   private NavPilot pilot() {
      if (!this.pilotLoaded) {
         this.pilotLoaded = true;
         this.pilot = NavPilot.load(this.pilotModelFile);

         if (this.pilot == null && this.output != null) {
            this.output.error("nav.pilot_missing");
         }
      }

      return this.pilot;
   }

   /**
    * The pilot's observation: subgoal-relative scalars plus five terrain rays toward the subgoal. Unloaded
    * ground reads as a deep blocked hole, which is exactly how the grid search treats it too.
    */
   private NavPilot.Observation observePilot(final BotPlayer player, final int tx, final int ty, final int tz) {
      double dx = tx + 0.5 - player.x();
      double dz = tz + 0.5 - player.z();
      double bearing = Math.atan2(dz, dx);
      float wanted = (float) (Math.toDegrees(bearing) - 90.0);
      double error = Math.toRadians(wrapAngle(wanted - player.yaw()));

      double[] rays = new double[NavPilot.RAY_DEGREES.length * NavPilot.RAY_DISTANCES.length * NavPilot.RAY_VALUES];

      for (int dir = 0; dir < NavPilot.RAY_DEGREES.length; dir++) {
         double angle = bearing + Math.toRadians(NavPilot.RAY_DEGREES[dir]);

         for (int d = 0; d < NavPilot.RAY_DISTANCES.length; d++) {
            int distance = NavPilot.RAY_DISTANCES[d];
            int x = player.blockX() + (int) Math.round(Math.cos(angle) * distance);
            int z = player.blockZ() + (int) Math.round(Math.sin(angle) * distance);
            int base = (dir * NavPilot.RAY_DISTANCES.length + d) * NavPilot.RAY_VALUES;

            if (!this.world.isChunkLoaded(x, z)) {
               rays[base] = 0.0;
               rays[base + 1] = 1.0;
               rays[base + 2] = 1.0;
               continue;
            }

            int ground = Integer.MIN_VALUE;
            for (int offset = 0; offset <= 3 && ground == Integer.MIN_VALUE; offset++) {
               if (Pathfinder.standable(this.world, x, player.blockY() + offset, z)) {
                  ground = player.blockY() + offset;
               } else if (Pathfinder.standable(this.world, x, player.blockY() - offset, z)) {
                  ground = player.blockY() - offset;
               }
            }

            double delta = ground == Integer.MIN_VALUE ? -3.0 : ground - player.blockY();
            int feet = this.world.flags(x, player.blockY(), z);
            int head = this.world.flags(x, player.blockY() + 1, z);

            rays[base] = Math.max(-1.0, Math.min(1.0, delta / 3.0)) * 0.5 + 0.5;
            rays[base + 1] = (feet & BotWorld.PASSABLE) == 0 ? 1.0 : 0.0;
            rays[base + 2] = (head & BotWorld.PASSABLE) == 0 ? 1.0 : 0.0;
            rays[base + 3] = (feet & BotWorld.WATER) != 0 ? 1.0 : 0.0;
            rays[base + 4] = this.world.isHazard(x, player.blockY(), z) || this.world.isHazard(x, player.blockY() - 1, z) ? 1.0 : 0.0;
            rays[base + 5] = (feet & BotWorld.CLIMBABLE) != 0 ? 1.0 : 0.0;
         }
      }

      return new NavPilot.Observation(
         Math.sin(error),
         Math.cos(error),
         Math.sqrt(dx * dx + dz * dz),
         ty - player.y(),
         player.onGround(),
         player.inWater(),
         this.world.isClimbable(player.blockX(), player.blockY(), player.blockZ()),
         player.horizontalSpeed(),
         player.foodLevel() > SPRINT_FOOD,
         this.options.allowDig(),
         rays,
         this.farField(player, bearing),
         this.memory.clone()
      );
   }

   /**
    * The far field: 8 sectors x 4 rings of terrain statistics out to the view radius, sector 0 centered on
    * the subgoal bearing. This is what lets the pilot see a wall band, a river or an open flank long before
    * the 3-block rays feel it. Recomputed every 4 ticks (terrain changes slowly at this scale) and cached.
    */
   private double[] farField(final BotPlayer player, final double bearing) {
      int radius = this.viewRadius;
      if (this.farField != null && this.farFieldRadius == radius && this.elapsed - this.farFieldTick < 4) {
         return this.farField;
      }

      int cells = NavPilot.FAR_SECTORS * NavPilot.FAR_RINGS;
      int[] total = new int[cells];
      int[] standable = new int[cells];
      int[] water = new int[cells];
      int[] hazard = new int[cells];
      int[] blocked = new int[cells];
      double[] deltaSum = new double[cells];

      for (int dx = -radius; dx <= radius; dx += 2) {
         for (int dz = -radius; dz <= radius; dz += 2) {
            double dist = Math.hypot(dx, dz);
            if (dist < 1.0 || dist > radius) {
               continue;
            }

            double relative = Math.toDegrees(Math.atan2(dz, dx) - bearing);
            int sector = (int) Math.floor(((relative + 360.0 + 22.5) % 360.0) / 45.0) % NavPilot.FAR_SECTORS;
            int ring = dist <= radius / 8.0 ? 0 : dist <= radius / 4.0 ? 1 : dist <= radius / 2.0 ? 2 : 3;
            int cell = sector * NavPilot.FAR_RINGS + ring;
            int x = player.blockX() + dx;
            int z = player.blockZ() + dz;
            total[cell]++;

            if (!this.world.isChunkLoaded(x, z)) {
               blocked[cell]++;
               continue;
            }

            int feet = this.world.flags(x, player.blockY(), z);
            if ((feet & BotWorld.WATER) != 0) {
               water[cell]++;
            }
            if (this.world.isHazard(x, player.blockY(), z) || this.world.isHazard(x, player.blockY() - 1, z)) {
               hazard[cell]++;
            }
            if ((feet & BotWorld.PASSABLE) == 0) {
               blocked[cell]++;
            }

            int ground = Integer.MIN_VALUE;
            for (int offset = 0; offset <= 3 && ground == Integer.MIN_VALUE; offset++) {
               if (Pathfinder.standable(this.world, x, player.blockY() + offset, z)) {
                  ground = player.blockY() + offset;
               } else if (Pathfinder.standable(this.world, x, player.blockY() - offset, z)) {
                  ground = player.blockY() - offset;
               }
            }

            if (ground != Integer.MIN_VALUE) {
               standable[cell]++;
               deltaSum[cell] += ground - player.blockY();
            }
         }
      }

      double[] out = new double[cells * NavPilot.FAR_VALUES];
      for (int sector = 0; sector < NavPilot.FAR_SECTORS; sector++) {
         for (int ring = 0; ring < NavPilot.FAR_RINGS; ring++) {
            int cell = sector * NavPilot.FAR_RINGS + ring;
            int count = Math.max(1, total[cell]);
            out[NavPilot.farIndex(sector, ring, 0)] = (double) standable[cell] / count;
            out[NavPilot.farIndex(sector, ring, 1)] = (double) water[cell] / count;
            out[NavPilot.farIndex(sector, ring, 2)] = (double) hazard[cell] / count;
            out[NavPilot.farIndex(sector, ring, 3)] = (double) blocked[cell] / count;
            double mean = standable[cell] == 0 ? 0.0 : deltaSum[cell] / standable[cell];
            out[NavPilot.farIndex(sector, ring, 4)] = Math.max(-1.0, Math.min(1.0, mean / 8.0)) * 0.5 + 0.5;
         }
      }

      this.farField = out;
      this.farFieldTick = this.elapsed;
      this.farFieldRadius = radius;
      return out;
   }

   /**
    * Appends this tick to the frame-stack memory: the action taken plus the few facts that tell the network
    * whether it worked (progress, alignment, what is ahead). Shifts the window so the oldest tick drops out.
    */
   private void rememberTick(final BotPlayer player, final NavPilot.Action action, final int tx, final int tz) {
      double dx = tx + 0.5 - player.x();
      double dz = tz + 0.5 - player.z();
      float wanted = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
      double error = Math.toRadians(wrapAngle(wanted - player.yaw()));
      boolean moved = Double.isNaN(this.lastTickX)
         || Math.abs(player.x() - this.lastTickX) + Math.abs(player.z() - this.lastTickZ) >= 0.1;
      this.lastTickX = player.x();
      this.lastTickZ = player.z();

      int ax = Integer.signum(tx - player.blockX());
      int az = Integer.signum(tz - player.blockZ());
      if (ax != 0 && az != 0) {
         if (Math.abs(dx) >= Math.abs(dz)) {
            az = 0;
         } else {
            ax = 0;
         }
      }
      boolean aheadBlocked = true;
      if (ax != 0 || az != 0) {
         int x = player.blockX() + ax;
         int z = player.blockZ() + az;
         aheadBlocked = !this.world.isChunkLoaded(x, z)
            || (this.world.flags(x, player.blockY(), z) & BotWorld.PASSABLE) == 0;
      }

      int stride = NavPilot.MEMORY_VALUES;
      System.arraycopy(this.memory, stride, this.memory, 0, this.memory.length - stride);
      int base = this.memory.length - stride;
      java.util.Arrays.fill(this.memory, base, this.memory.length, 0.0);
      this.memory[base + action.ordinal()] = 1.0;
      this.memory[base + 12] = Math.min(1.0, Math.sqrt(dx * dx + dz * dz) / 32.0);
      this.memory[base + 13] = Math.sin(error) * 0.5 + 0.5;
      this.memory[base + 14] = Math.cos(error) * 0.5 + 0.5;
      this.memory[base + 15] = aheadBlocked ? 1.0 : 0.0;
      this.memory[base + 16] = moved ? 1.0 : 0.0;
   }

   /** Presses exactly the keys the chosen action names; every moving action aims at the subgoal first. */
   private void applyPilot(final BotPlayer player, final NavPilot.Action action, final int tx, final int ty, final int tz) {
      this.controls.releaseAll();

      if (action == NavPilot.Action.IDLE) {
         return;
      }

      if (action == NavPilot.Action.DIG) {
         this.pilotDig(player, tx, tz);
         return;
      }

      this.controls.aimAt(tx + 0.5, player.y() + player.eyeHeight(), tz + 0.5, 32.0F);

      switch (action) {
         case ALIGN -> {
         }
         case FORWARD -> this.controls.setForward(true);
         case SPRINT -> {
            this.controls.setForward(true);
            this.controls.setSprint(true);
         }
         case JUMP -> {
            this.controls.setForward(true);
            this.controls.setJump(true);
         }
         case SPRINT_JUMP -> {
            this.controls.setForward(true);
            this.controls.setJump(true);
            this.controls.setSprint(true);
         }
         case CLIMB_DOWN -> this.controls.setSneak(true);
         case LEFT -> this.controls.setLeft(true);
         case RIGHT -> this.controls.setRight(true);
         case BACK -> this.controls.setBack(true);
         case SNEAK_FORWARD -> {
            this.controls.setSneak(true);
            this.controls.setForward(true);
         }
         default -> {
         }
      }
   }

   /** The dig action: break the blocking cell toward the subgoal, feet first then head, tool price gated. */
   private void pilotDig(final BotPlayer player, final int tx, final int tz) {
      int ax = Integer.signum(tx - player.blockX());
      int az = Integer.signum(tz - player.blockZ());

      if (ax != 0 && az != 0) {
         if (Math.abs(tx + 0.5 - player.x()) >= Math.abs(tz + 0.5 - player.z())) {
            az = 0;
         } else {
            ax = 0;
         }
      }

      if (ax == 0 && az == 0) {
         return;
      }

      int x = player.blockX() + ax;
      int z = player.blockZ() + az;
      int y = player.blockY();

      if ((this.world.flags(x, y, z) & BotWorld.PASSABLE) == 0 && this.controls.digTicks(x, y, z) >= 0) {
         this.controls.aimAt(x + 0.5, y + 0.5, z + 0.5, 45.0F);
         this.controls.breakStep(x, y, z);
         return;
      }

      if ((this.world.flags(x, y + 1, z) & BotWorld.PASSABLE) == 0 && this.controls.digTicks(x, y + 1, z) >= 0) {
         this.controls.aimAt(x + 0.5, y + 1.5, z + 0.5, 45.0F);
         this.controls.breakStep(x, y + 1, z);
         return;
      }

      // Nothing breakable ahead: keep walking instead of swinging at air.
      this.controls.aimAt(tx + 0.5, player.y() + player.eyeHeight(), tz + 0.5, 32.0F);
      this.controls.setForward(true);
   }

   // ==================== elytra ====================

   private void glide(final BotPlayer player) {
      if (!player.elytraEquipped()) {
         // Equipping from the backpack is a server-confirmed inventory click; do not judge it from one old snapshot.
         if (this.elapsed > WING_TICKS) {
            this.abort("nav.no_elytra");
         }
         return;
      }

      if (!player.gliding()) {
         // Two ways to open the wings, switchable because anticheats differ:
         //   -Deml.elytra.direct=true  send START_FALL_FLYING directly (deterministic, but some servers flag it)
         //   default                   pulse the jump key and let vanilla do it, so nothing but an ordinary
         //                             player input ever reaches the server
         boolean direct = Boolean.parseBoolean(System.getProperty("eml.elytra.direct", "false"));

         if (player.onGround()) {
            this.controls.setJump(true);
         } else if (direct) {
            this.controls.openElytra();
         } else {
            // An edge, not a held key: vanilla only reacts to a fresh press.
            this.controls.setJump((this.elapsed % 6) < 3);
         }

         if (this.elapsed % 8 == 0) {
            this.controls.setForward(true);
         }

         if (this.elapsed > WING_TICKS) {
            this.abort("nav.elytra_failed");
         }

         return;
      }

      if (this.glideStage == GlideStage.OPEN) {
         this.glideStage = GlideStage.CRUISE;
         this.cruiseY = Math.max(player.y() + 25.0, this.goalY + 30.0);
         this.output.line("nav.fly_started", at(this.goalX, this.goalY, this.goalZ));
      }

      if (player.onGround() || player.inWater()) {
         this.complete();
         return;
      }

      if (this.siteLocked && this.elapsed % 20 == 0 && this.world.isChunkLoaded(this.goalX, this.goalZ)
         && !Pathfinder.standable(this.world, this.goalX, this.goalY, this.goalZ)) {
         this.siteLocked = false;
      }

      if (!this.siteLocked && this.world.isChunkLoaded(this.approachX, this.approachZ) && !this.pickTouchdown()) {
         this.abort("nav.no_landing");
         return;
      }

      double horizontal = Math.sqrt(sq(this.goalX + 0.5 - player.x()) + sq(this.goalZ + 0.5 - player.z()));
      if (this.glideStage != GlideStage.DIVE && horizontal < 45.0) {
         this.glideStage = GlideStage.DIVE;
      }

      double aimY;

      if (this.glideStage == GlideStage.DIVE) {
         aimY = this.goalY + 1.0;
      } else if (player.y() < this.cruiseY - 6.0) {
         aimY = player.y() + 40.0;
      } else if (player.y() > this.cruiseY + 12.0) {
         aimY = player.y() - 30.0;
      } else {
         aimY = player.y() - 4.0;
      }

      this.controls.aimAt(this.goalX + 0.5, aimY, this.goalZ + 0.5, 25.0F);
      this.controls.setSprint(true);

      // A firework is the only thing that keeps an elytra flying in survival - including one that still sits
      // in the backpack, which is why the slot comes from the controls facade rather than the snapshot.
      if (this.glideStage != GlideStage.DIVE && this.rocketTimer-- <= 0
         && (player.horizontalSpeed() < 0.9 || player.y() < this.cruiseY - 12.0)) {
         int slot = this.controls.ensureFirework();

         if (slot >= 0) {
            this.controls.useItem();
            this.rocketTimer = ROCKET_DELAY;
         }
      }
   }

   // ==================== vehicles ====================

   private void steer(final BotPlayer player) {
      if (!player.riding()) {
         this.saddleStage = SaddleStage.BOARD;

         // Walk toward the destination and try to get on the most suitable rideable thing on the way: a boat
         // when the route needs water, a horse on land, a cart for everything else.
         if (this.controls.mountPreferred(SADDLE_RANGE, this.boatPreferred)) {
            this.saddleTicks = 0;
         } else if (++this.saddleTicks > SADDLE_TICKS) {
            this.abort("nav.mount_failed");
            return;
         }

         boolean aimed = this.controls.aimAt(this.goalX + 0.5, player.y() + player.eyeHeight(), this.goalZ + 0.5, 32.0F);
         if (aimed) {
            this.controls.setForward(true);
         }

         return;
      }

      this.saddleStage = SaddleStage.DRIVE;
      this.saddleTicks = 0;

      double horizontal = Math.sqrt(sq(this.goalX + 0.5 - player.x()) + sq(this.goalZ + 0.5 - player.z()));
      if (horizontal < 3.0) {
         this.saddleStage = SaddleStage.LEAVE;
         // Sneak is the vanilla dismount.
         this.controls.setSneak(true);

         if (++this.exitTicks > 20) {
            this.complete();
         }

         return;
      }

      this.controls.aimAt(this.goalX + 0.5, player.y() + player.eyeHeight(), this.goalZ + 0.5, 32.0F);
      this.controls.setForward(true);
      this.controls.setSprint(true);

      if (player.vehicle() != null && player.vehicle().toLowerCase(Locale.ROOT).contains("boat")) {
         // A boat turns with the strafe keys, not with the look direction.
         float wanted = (float) (Math.toDegrees(Math.atan2(this.goalZ + 0.5 - player.z(), this.goalX + 0.5 - player.x())) - 90.0);
         float error = wrapAngle(wanted - player.yaw());
         this.controls.setRight(error > 6.0F);
         this.controls.setLeft(error < -6.0F);
      }
   }

   // ==================== progress helpers ====================

   private void onward() {
      this.cursor++;
      this.pointTicks = 0;
      this.idleCount = 0;
      this.hopChain = 0;
   }

   /**
    * Fast-forwards waypoints the body is already standing in. Sprinting overshoots, and so does a jump that
    * clears two cells; without this the follower would walk back to a cell it has passed.
    */
   private void overrun(final BotPlayer player) {
      for (int ahead = Math.min(this.route.size() - 1, this.cursor + 3); ahead >= this.cursor; ahead--) {
         Pathfinder.Step candidate = this.route.get(ahead);

         if (candidate.x() == player.blockX() && candidate.z() == player.blockZ()
            && Math.abs(candidate.y() - player.blockY()) <= 1) {
            this.cursor = ahead + 1;
            this.pointTicks = 0;
            return;
         }
      }
   }

   /**
    * Whether the jump key belongs down this tick.
    *
    * <p>This is vanilla's auto-jump reduced to the grid the navigator already works on: look at the cell
    * the body is walking into, and hop when it blocks at foot level but has room above it - a one-block
    * step, not a wall - provided the body itself has head room. Asking for a perfect line-up against the
    * waypoint centre first is exactly how a bot ends up pressed against a step, looking down, never
    * jumping.
    */
   private boolean hopDue(final BotPlayer player, final Pathfinder.Step step) {
      if (step.kind() == Pathfinder.StepKind.PARKOUR) {
         // A gap jump has its own timing: sprint, then hop at the edge. Handled by the caller.
         return false;
      }

      int ax = Integer.signum(step.x() - player.blockX());
      int az = Integer.signum(step.z() - player.blockZ());

      if (ax == 0 && az == 0) {
         return false;
      }

      if (ax != 0 && az != 0) {
         // Diagonal approach: hop along the dominant axis, the way a walking body would.
         if (Math.abs(step.x() + 0.5 - player.x()) >= Math.abs(step.z() + 0.5 - player.z())) {
            az = 0;
         } else {
            ax = 0;
         }
      }

      int aheadX = player.blockX() + ax;
      int aheadZ = player.blockZ() + az;
      boolean blocked = (this.world.flags(aheadX, player.blockY(), aheadZ) & BotWorld.PASSABLE) == 0;
      boolean roomOnTop = (this.world.flags(aheadX, player.blockY() + 1, aheadZ) & BotWorld.PASSABLE) != 0;
      boolean headRoom = (this.world.flags(player.blockX(), player.blockY() + 2, player.blockZ()) & BotWorld.PASSABLE) != 0;

      return blocked && roomOnTop && headRoom;
   }

   /** The sprint rule: straight ahead, fed, and a floor one waypoint beyond the next. */
   private boolean sprintSafe(final BotPlayer player) {
      if (player.foodLevel() <= SPRINT_FOOD || this.cursor + 1 >= this.route.size()) {
         return false;
      }

      Pathfinder.Step here = this.route.get(this.cursor);
      Pathfinder.Step next = this.route.get(this.cursor + 1);

      if (next.kind() != Pathfinder.StepKind.WALK || next.y() != here.y()) {
         return false;
      }

      if (this.cursor + 2 < this.route.size()) {
         Pathfinder.Step beyond = this.route.get(this.cursor + 2);

         if ((this.world.flags(beyond.x(), beyond.y() - 1, beyond.z()) & BotWorld.FLOOR) == 0) {
            return false;
         }
      }

      double hereX = here.x() + 0.5 - player.x();
      double hereZ = here.z() + 0.5 - player.z();
      double nextX = next.x() + 0.5 - player.x();
      double nextZ = next.z() + 0.5 - player.z();
      double lengths = Math.sqrt(hereX * hereX + hereZ * hereZ) * Math.sqrt(nextX * nextX + nextZ * nextZ);

      return lengths > 0.0 && (hereX * nextX + hereZ * nextZ) / lengths > HEADING_ALIGN;
   }

   private void stallWatch(final BotPlayer player) {
      if (this.elapsed % 10 != 0) {
         return;
      }

      double moved = Math.abs(player.x() - this.anchorX) + Math.abs(player.z() - this.anchorZ);
      this.anchorX = player.x();
      this.anchorZ = player.z();

      if (moved > 0.15) {
         this.idleCount = 0;
         return;
      }

      if (++this.idleCount < 3) {
         return;
      }

      this.idleCount = 0;
      this.hopChain++;

      // Hop, and keep hopping: one tick of the key is not enough when the body is wedged against a block, and
      // re-planning on the first failed attempt only reproduces the same route.
      this.controls.setJump(true);

      if (this.hopChain > 6) {
         this.replot(player, "stuck");
      }
   }

   private void complete() {
      this.controls.cancelBreak();
      this.controls.releaseAll();
      this.mode = Mode.IDLE;
      this.detail = "arrived";
      this.logOutcome("arrived");

      if (this.output != null) {
         long seconds = Math.max(0L, (System.currentTimeMillis() - this.begunAt) / 1000L);
         this.output.line("nav.arrived", at(this.goalX, this.goalY, this.goalZ), seconds, this.route.size());
      }
   }

   /** Ends the trip, releasing every key on the way out. {@code messageKey} is a complete sentence. */
   private void abort(final String messageKey) {
      if (this.controls != null) {
         this.controls.cancelBreak();
         this.controls.releaseAll();
      }

      this.mode = Mode.IDLE;
      this.route = List.of();
      this.cursor = 0;
      // The published detail is a neutral word ("timeout", "stuck"), so a status read from another thread
      // does not have to know anything about localisation.
      this.detail = messageKey.substring(messageKey.lastIndexOf('.') + 1);
      this.logOutcome(this.detail);

      if (this.output != null) {
         this.output.line(messageKey);
      }
   }

   /** The outcome half of the experience log; only trips that recorded at least one decision get one. */
   private void logOutcome(final String outcome) {
      if (!this.tripLogged || this.journal == null) {
         return;
      }

      long seconds = Math.max(0L, (System.currentTimeMillis() - this.begunAt) / 1000L);
      this.journal.finish(this.tripSeq, outcome, seconds);
      this.journal.flush();
      this.tripLogged = false;
   }

   // ==================== helpers ====================

   private boolean pickTouchdown() {
      int[] best = null;

      for (int radius = 0; radius <= SITE_RADIUS && best == null; radius++) {
         double bestScore = Double.MAX_VALUE;

         for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
               if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) {
                  continue;
               }

               int x = this.approachX + dx;
               int z = this.approachZ + dz;
               if (!this.world.isChunkLoaded(x, z)) {
                  continue;
               }

               int y = this.columnTop(x, z);
               if (y == Integer.MIN_VALUE) {
                  continue;
               }

               double score = dx * dx + dz * dz + Math.abs(y - this.approachY) * 0.25;
               if (score < bestScore) {
                  best = new int[]{x, y, z};
                  bestScore = score;
               }
            }
         }
      }

      if (best == null) {
         return false;
      }

      if (best[0] != this.approachX || best[1] != this.approachY || best[2] != this.approachZ) {
         this.output.line("nav.target_adjusted", at(this.approachX, this.approachY, this.approachZ),
            at(best[0], best[1], best[2]));
      }

      this.goalX = best[0];
      this.goalY = best[1];
      this.goalZ = best[2];
      this.siteLocked = true;
      return true;
   }

   /** Highest safe landing cell in a column; a requested Y in mid-air therefore cannot trap the approach. */
   private int columnTop(final int x, final int z) {
      for (int y = this.world.maxY(); y > this.world.minY(); y--) {
         if (Pathfinder.standable(this.world, x, y, z)) {
            return y;
         }
      }

      return Integer.MIN_VALUE;
   }

   /** Nearest standable cell at that column, upwards first and then downwards from {@code fromY}. */
   private int groundAt(final int x, final int z, final int fromY) {
      if (!this.world.isChunkLoaded(x, z)) {
         return Integer.MIN_VALUE;
      }

      for (int offset = 0; offset <= 12; offset++) {
         if (Pathfinder.standable(this.world, x, fromY + offset, z)) {
            return fromY + offset;
         }

         if (Pathfinder.standable(this.world, x, fromY - offset, z)) {
            return fromY - offset;
         }
      }

      return Integer.MIN_VALUE;
   }

   private static int allowance(final Pathfinder.Step step) {
      return step.kind() == Pathfinder.StepKind.DIG || step.kind() == Pathfinder.StepKind.DIG_DOWN ? MINE_TICKS : MOVE_TICKS;
   }

   /** Absolute coordinates, with {@code ~} and {@code ~n} resolved against {@code origin}. */
   private static int parseCoord(final String token, final int origin) {
      String text = token.trim();

      if (text.startsWith("~")) {
         return text.length() == 1 ? origin : origin + Integer.parseInt(text.substring(1));
      }

      return Integer.parseInt(text);
   }

   private static long pack(final int x, final int y, final int z) {
      return ((long) (x & 0x1FFFFFF) << 38) | ((long) (z & 0x1FFFFFF) << 13) | (y & 0xFFF);
   }

   private static double sq(final double value) {
      return value * value;
   }

   /** Minecraft's yaw wraparound, without importing the game's maths helper. */
   private static float wrapAngle(final float value) {
      float wrapped = value % 360.0F;

      if (wrapped >= 180.0F) {
         wrapped -= 360.0F;
      }

      if (wrapped < -180.0F) {
         wrapped += 360.0F;
      }

      return wrapped;
   }

   private static String at(final int x, final int y, final int z) {
      return x + ", " + y + ", " + z;
   }
}
