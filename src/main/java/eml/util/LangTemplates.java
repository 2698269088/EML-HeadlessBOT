package eml.util;

import java.io.InputStream;
import java.util.Locale;

/**
 * Localised configuration templates: the built-in features seed their config files from jar resources,
 * and this helper picks the variant matching the console language instead of always the English one.
 *
 * <p>Convention: next to the base template {@code /<feature>/config.yml} (which is the en_us/default
 * text) ship {@code /<feature>/config.<code>.yml} for each supported language. {@link #open} tries the
 * exact language code first and falls back to the base template, so a missing translation degrades to
 * English rather than to no config at all. Only comments and user-facing example text differ between
 * variants; keys, defaults and server-matching strings stay identical.
 *
 * <p>Nothing here throws: a template facility that can break first-run seeding is worse than an
 * English comment block.
 */
public final class LangTemplates {
   private LangTemplates() {
   }

   /**
    * Opens the template for {@code language} (a {@code BotLang} code like {@code zh_cn}), or the base
    * resource when no variant exists. Returns null only when the base resource itself is absent.
    *
    * @param owner    the class whose classloader holds the resources
    * @param resource the base template path, e.g. {@code /autologin/config.yml}
    * @param language the resolved console language; null/blank/en_us selects the base directly
    */
   public static InputStream open(final Class<?> owner, final String resource, final String language) {
      String code = language == null ? "" : language.trim().toLowerCase(Locale.ROOT).replace('-', '_');

      if (!code.isEmpty() && !"en_us".equals(code)) {
         int dot = resource.lastIndexOf('.');
         if (dot > 0) {
            String localized = resource.substring(0, dot) + "." + code + resource.substring(dot);
            InputStream stream = owner.getResourceAsStream(localized);
            if (stream != null) {
               return stream;
            }
         }
      }

      return owner.getResourceAsStream(resource);
   }
}