package top.mcocet.hlbot.chatbox;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One classification pattern: a regex plus optional sender/body templates, the same shape AutoLogin uses
 * for its string fields. {@code {{g1}}...{{g9}}} interpolate the regex capture groups, so a server's
 * whisper format can be turned into a sender and a clean body:
 *
 * <pre>
 * - regex: '(?i)^(\S+) whispers to you: (.*)$'
 *   sender: "{{g1}}"
 *   body: "{{g2}}"
 * </pre>
 *
 * <p>With no templates, group 1 becomes the sender and group 2 the body when they exist; otherwise the
 * sender stays unknown and the body is the whole line. A malformed entry yields null from {@link #from}
 * and is skipped by the config loader rather than breaking classification.
 */
public final class ChatPattern {
   private final Pattern pattern;
   private final String senderTemplate;
   private final String bodyTemplate;

   private ChatPattern(final Pattern pattern, final String senderTemplate, final String bodyTemplate) {
      this.pattern = pattern;
      this.senderTemplate = senderTemplate;
      this.bodyTemplate = bodyTemplate;
   }

   /** Parses one {@code {regex, sender?, body?}} entry; null when the regex is missing or invalid. */
   public static ChatPattern from(final Object item) {
      if (!(item instanceof Map<?, ?> map)) {
         return null;
      }

      Object regex = map.get("regex");
      if (regex == null || String.valueOf(regex).isBlank()) {
         return null;
      }

      try {
         return new ChatPattern(
            Pattern.compile(String.valueOf(regex)),
            template(map.get("sender")),
            template(map.get("body"))
         );
      } catch (RuntimeException malformed) {
         return null;
      }
   }

   private static String template(final Object value) {
      if (value == null) {
         return null;
      }
      String text = String.valueOf(value);
      return text.isBlank() ? null : text;
   }

   /** What one matched line yielded: a sender (possibly null) and a body (never null). */
   public record Match(String sender, String body) {
   }

   /** Applies the pattern; null when it does not match. */
   public Match match(final String text) {
      Matcher matcher = this.pattern.matcher(text);
      if (!matcher.find()) {
         return null;
      }

      String sender = this.senderTemplate != null
         ? interpolate(this.senderTemplate, matcher)
         : group(matcher, 1);
      String body = this.bodyTemplate != null
         ? interpolate(this.bodyTemplate, matcher)
         : (matcher.groupCount() >= 2 ? group(matcher, 2) : text);

      return new Match(sender == null || sender.isBlank() ? null : sender.trim(), body == null ? text : body);
   }

   private static String group(final Matcher matcher, final int index) {
      if (index > matcher.groupCount()) {
         return null;
      }
      String value = matcher.group(index);
      return value == null ? "" : value;
   }

   /** Replaces {{g1}}..{{g9}} with the capture groups; an absent group interpolates as empty. */
   private static String interpolate(final String template, final Matcher matcher) {
      String out = template;
      for (int i = 1; i <= 9; i++) {
         String token = "{{g" + i + "}}";
         if (out.contains(token)) {
            out = out.replace(token, group(matcher, i));
         }
      }
      return out;
   }
}