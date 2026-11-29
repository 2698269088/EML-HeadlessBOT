package top.mcocet.hlbot.autologin;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

/**
 * The login-flow template library, loaded from a config file ({@code config/autologin-templates.yml})
 * rather than hardcoded. A template is just a named list of rules whose actions reference
 * {@code {{password}}} / {@code {{email}}}; selecting one in {@code autologin.yml} via {@code templates:}
 * merges its rules with the user's custom {@code rules} before sorting.
 *
 * <p>The file is seeded from the bundled {@code /autologin/templates.yml} on first run, then owned by the
 * user: templates can be added, edited or deleted freely and {@code autologin reload} re-reads them. There
 * are no built-in rules in code any more - an empty or missing file simply means no templates.
 */
final class TemplateLibrary {
   private static final Logger LOGGER = LoggerFactory.getLogger("AutoLogin");

   private final File file;
   private volatile Map<String, List<Rule>> templates = new LinkedHashMap<>();

   TemplateLibrary(final File file) {
      this.file = file;
      this.seed();
      this.reload();
   }

   /** Copies the bundled library out once, so the user starts with the common flows but owns the file. */
   private void seed() {
      if (this.file.isFile()) {
         return;
      }

      try (InputStream template = TemplateLibrary.class.getResourceAsStream("/autologin/templates.yml")) {
         if (template == null) {
            return;
         }
         Files.createDirectories(this.file.getParentFile().toPath());
         Files.copy(template, this.file.toPath());
      } catch (Exception failed) {
         LOGGER.warn("[AutoLogin] could not seed {}", this.file.getName(), failed);
      }
   }

   /** Re-reads the library file; a malformed file degrades to "no templates" rather than breaking login. */
   synchronized void reload() {
      Map<String, List<Rule>> loaded = new LinkedHashMap<>();

      if (this.file.isFile()) {
         try (InputStream stream = Files.newInputStream(this.file.toPath())) {
            Map<String, Object> root = YamlUtil.map(new Yaml().load(stream));
            for (Map.Entry<String, Object> entry : root.entrySet()) {
               Map<String, Object> definition = YamlUtil.map(entry.getValue());
               List<Rule> rules = new ArrayList<>();
               Object items = definition.get("rules");
               if (items instanceof List<?> list) {
                  int index = 0;
                  for (Object item : list) {
                     rules.add(Rule.from(item, index++));
                  }
               }
               loaded.put(entry.getKey(), rules);
            }
         } catch (Exception failed) {
            LOGGER.error("[AutoLogin] template library '{}' failed to parse", this.file.getName(), failed);
         }
      }

      this.templates = loaded;
   }

   synchronized Set<String> names() {
      return new LinkedHashSet<>(this.templates.keySet());
   }

   synchronized List<Rule> expand(final String name) {
      List<Rule> rules = this.templates.get(name == null ? "" : name.trim());
      if (rules == null) {
         LOGGER.warn("[AutoLogin] unknown template '{}' (available {})", name, this.names());
         return List.of();
      }
      return rules;
   }
}