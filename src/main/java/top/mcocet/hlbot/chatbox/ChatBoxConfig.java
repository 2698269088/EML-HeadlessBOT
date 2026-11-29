package top.mcocet.hlbot.chatbox;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.yaml.snakeyaml.Yaml;

/**
 * Parsed {@code chatbox.yml}, structured like {@code autologin.yml}: top-level {@code enabled},
 * {@code historySize} and the {@code private}/{@code public} pattern lists, plus {@code servers} profiles
 * that REPLACE the pattern lists for one exact host or host:port (host names case-insensitive, first
 * match in file order wins, a bare host matches any port).
 */
final class ChatBoxConfig {
   private final boolean enabled;
   private final int historySize;
   private final List<ChatPattern> privatePatterns;
   private final List<ChatPattern> publicPatterns;
   private final List<ServerProfile> servers;

   private ChatBoxConfig(final boolean enabled, final int historySize, final List<ChatPattern> privatePatterns,
                         final List<ChatPattern> publicPatterns, final List<ServerProfile> servers) {
      this.enabled = enabled;
      this.historySize = historySize;
      this.privatePatterns = privatePatterns;
      this.publicPatterns = publicPatterns;
      this.servers = servers;
   }

   static ChatBoxConfig load(final File file) {
      if (!file.isFile()) {
         return empty();
      }

      try (InputStream stream = Files.newInputStream(file.toPath())) {
         Map<String, Object> map = map(new Yaml().load(stream));

         boolean enabled = bool(map.get("enabled"), true);
         int historySize = integer(map.get("historySize"), 200);
         List<ChatPattern> privatePatterns = patterns(map.get("private"));
         List<ChatPattern> publicPatterns = patterns(map.get("public"));

         List<ServerProfile> servers = new ArrayList<>();
         for (Map.Entry<String, Object> entry : map(map.get("servers")).entrySet()) {
            Map<String, Object> profile = map(entry.getValue());
            servers.add(new ServerProfile(
               entry.getKey(),
               profile.containsKey("enabled") ? bool(profile.get("enabled"), true) : null,
               patterns(profile.get("private")),
               patterns(profile.get("public"))
            ));
         }

         return new ChatBoxConfig(enabled, historySize, privatePatterns, publicPatterns, servers);
      } catch (Exception failed) {
         throw new IllegalStateException("cannot parse " + file.getName() + ": " + failed.getMessage(), failed);
      }
   }

   static ChatBoxConfig empty() {
      return new ChatBoxConfig(false, 200, List.of(), List.of(), List.of());
   }

   /** The effective settings for one server: a matching profile replaces the top-level pattern lists. */
   Selection select(final String host, final int port) {
      for (ServerProfile profile : this.servers) {
         if (profile.matches(host, port)) {
            return new Selection(
               profile.enabled() == null ? this.enabled : profile.enabled(),
               profile.privatePatterns(),
               profile.publicPatterns(),
               profile.address()
            );
         }
      }

      // No config entry: fall back to the top-level defaults. Server profiles are entirely config-driven
      // (shipped in chatbox.yml, freely editable); there are no hardcoded per-server rules.
      return new Selection(this.enabled, this.privatePatterns, this.publicPatterns, "default");
   }

   int historySize() {
      return this.historySize;
   }

   record Selection(boolean enabled, List<ChatPattern> privatePatterns, List<ChatPattern> publicPatterns, String profile) {
   }

   private static List<ChatPattern> patterns(final Object value) {
      List<ChatPattern> out = new ArrayList<>();
      if (value instanceof List<?> list) {
         for (Object item : list) {
            ChatPattern pattern = ChatPattern.from(item);
            if (pattern != null) {
               out.add(pattern);
            }
         }
      }
      return out;
   }

   private record ServerProfile(String address, Boolean enabled,
                                List<ChatPattern> privatePatterns, List<ChatPattern> publicPatterns) {
      boolean matches(final String host, final int port) {
         String normalizedHost = normalizeHost(host);
         if (normalizedHost.isEmpty()) {
            return false;
         }

         String expected = this.address.trim().toLowerCase(Locale.ROOT);
         if (expected.equals(normalizedHost) || expected.equals("[" + normalizedHost + "]")) {
            return true;
         }

         return port > 0 && (expected.equals(normalizedHost + ":" + port)
            || expected.equals("[" + normalizedHost + "]:" + port));
      }
   }

   private static String normalizeHost(final String host) {
      String value = host == null ? "" : host.trim().toLowerCase(Locale.ROOT);
      if (value.length() > 1 && value.startsWith("[") && value.endsWith("]")) {
         return value.substring(1, value.length() - 1);
      }

      return value;
   }

   // ---- small YAML coercions, self-contained like the rest of the module ----

   private static Map<String, Object> map(final Object value) {
      if (value instanceof Map<?, ?> raw) {
         Map<String, Object> out = new LinkedHashMap<>();
         for (Map.Entry<?, ?> entry : raw.entrySet()) {
            out.put(String.valueOf(entry.getKey()), entry.getValue());
         }
         return out;
      }
      return new LinkedHashMap<>();
   }

   private static boolean bool(final Object value, final boolean fallback) {
      return value == null ? fallback : Boolean.parseBoolean(String.valueOf(value));
   }

   private static int integer(final Object value, final int fallback) {
      if (value instanceof Number number) {
         return number.intValue();
      }
      if (value != null) {
         try {
            return Integer.parseInt(String.valueOf(value).trim());
         } catch (NumberFormatException ignored) {
            return fallback;
         }
      }
      return fallback;
   }
}