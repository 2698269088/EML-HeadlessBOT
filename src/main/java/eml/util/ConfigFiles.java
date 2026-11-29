package eml.util;

import java.io.File;
import java.nio.file.Files;

/**
 * Single source of truth for where the bot's own configuration files live: {@code <gameDir>/config/}.
 *
 * <p>Every reader and writer of {@code bot.yml}, {@code autologin.yml}, {@code promo.yml},
 * {@code superpearl.yml} and {@code session.yml} resolves its path through {@link #resolve}, so the
 * bootstrap, the java agent (whose premain runs long before any config object exists) and the bot itself
 * can never disagree about which file they are looking at.
 *
 * <p>Files written by older builds sit in the game directory root; the first resolve moves each one into
 * {@code config/} so an upgrade keeps the user's settings. When both locations hold a file the new one
 * wins and the old one is left untouched.
 *
 * <p>Nothing here ever throws: a config facility that can break startup is worse than a misplaced file,
 * so an uncreatable directory or a failed move falls back to the legacy path instead of failing a launch.
 */
public final class ConfigFiles {
   /** The folder under the game directory that holds every configuration file. */
   public static final String DIRECTORY = "config";

   private ConfigFiles() {
   }

   /**
    * Returns {@code <gameDir>/config/<name>}, creating the folder and migrating a legacy
    * {@code <gameDir>/<name>} into it when present. Falls back to the legacy path when the folder cannot
    * be created or the move fails, so the bot keeps reading and writing a file it can actually reach.
    */
   public static File resolve(final File gameDirectory, final String name) {
      File legacy = new File(gameDirectory, name);
      File directory = new File(gameDirectory, DIRECTORY);
      File target = new File(directory, name);

      try {
         if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            return legacy;
         }

         if (legacy.isFile() && !target.isFile()) {
            Files.move(legacy.toPath(), target.toPath());
            LaunchLog.info("[config] moved " + name + " into " + DIRECTORY + "/");
         }

         return target;
      } catch (Exception failed) {
         LaunchLog.warn("[config] could not move " + name + " into " + DIRECTORY + "/: " + failed);
         return legacy.isFile() ? legacy : target;
      }
   }
}