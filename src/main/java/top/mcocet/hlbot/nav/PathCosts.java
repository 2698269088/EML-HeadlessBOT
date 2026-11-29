package top.mcocet.hlbot.nav;

/**
 * Extra per-cell prices the grid search pays on top of the plain step costs - the same idea vanilla mobs
 * use when their node evaluator assigns each block a category and each category a penalty, so a route
 * prefers an ordinary floor over wading, and keeps its distance from fire, lava and cacti instead of only
 * refusing to stand inside them.
 *
 * <p>Categories are facts produced by {@link eml.action.BotWorld} (which is the layer allowed to touch
 * block states); this record only carries what they are worth, and any caller may hand
 * {@link Pathfinder#find} a different table to change the bot's preferences - the way different mobs
 * override their defaults.
 *
 * @param water       wading through a water cell on foot (kept low: the bot swims crossings on purpose)
 * @param sticky      standing on a sticky floor (honey): passable, but slow and unpleasant
 * @param danger      next to a hazard source (fire, lava, cactus, powder snow, cobweb...), within one cell
 * @param dangerFloor standing on a floor that hurts (magma block): only when nothing cheaper exists
 */
public record PathCosts(float water, float sticky, float danger, float dangerFloor) {
   /**
    * The bot's own defaults: water stays cheap (swimming is a planned mode, not an accident), the rest
    * mirrors vanilla values.
    */
   public static final PathCosts DEFAULT = new PathCosts(1.5F, 8.0F, 8.0F, 16.0F);

   /**
    * The full vanilla behaviour: even water costs 8, exactly the default table a villager walks with.
    * Mostly useful to reproduce mob-like routes.
    */
   public static final PathCosts MOB = new PathCosts(8.0F, 8.0F, 8.0F, 16.0F);
}
