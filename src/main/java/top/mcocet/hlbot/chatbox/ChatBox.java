package top.mcocet.hlbot.chatbox;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import top.mcocet.hlbot.plugins.BotApi;
import top.mcocet.hlbot.plugins.Plugin;

/**
 * Built-in message classification: tells private messages apart from public chat, including the servers
 * that deliver whispers as plain system lines, and keeps the result in a readable inbox.
 *
 * <p>Structured like AutoLogin: the config lives in {@code config/chatbox.yml} (seeded from the bundled
 * template on first run), {@code servers} profiles pick different pattern lists per connected server, and
 * a MONITOR listener observes the chat event without ever touching the chat path itself. The inbox is the
 * public read surface - {@code BotApi.chatBox()} hands it to any plugin or built-in feature, from any
 * thread - and every classified line also fires {@code ChatClassifiedEvent} for reactive code.
 */
public final class ChatBox extends Plugin {
   /** One instance per process, reachable from {@code BotApi.chatBox()} even before installation. */
   public static final ChatBox INSTANCE = new ChatBox();

   private File file;
   private ChatBoxConfig config = ChatBoxConfig.empty();
   private final ChatInbox inbox = new ChatInbox();
   private volatile String currentHost = "";
   private volatile int currentPort;
   private volatile ChatBoxConfig.Selection selection = ChatBoxConfig.empty().select("", 0);
   private ChatBoxListener listener;
   private boolean listenerRegistered;

   private ChatBox() {
   }

   public void install(final File gameDirectory, final BotApi api) {
      this.file = eml.util.ConfigFiles.resolve(gameDirectory, "chatbox.yml");
      attach("ChatBox", this.file, api);
      this.seedDefault();
      this.reload();
   }

   /** The classified history; safe to read from any thread. */
   public ChatInbox inbox() {
      return this.inbox;
   }

   @Override
   public void onLoad() {
      // Everything is wired in install(); onLoad exists for the lifecycle shape only.
   }

   @Override
   public void onEnable() {
      this.registerListener();
   }

   private void registerListener() {
      if (this.listenerRegistered || this.getApi() == null) {
         return;
      }

      this.listener = new ChatBoxListener(this);
      this.getApi().registerEvents(this.listener, this);
      this.listenerRegistered = true;
   }

   /** Re-reads chatbox.yml and reapplies the current server's profile without a restart. */
   public synchronized void reload() {
      try {
         this.config = ChatBoxConfig.load(this.file);
      } catch (Exception failed) {
         this.getLogger().error("Could not read {}", this.file == null ? "chatbox.yml" : this.file.getName(), failed);
         this.config = ChatBoxConfig.empty();
      }

      this.inbox.capacity(this.config.historySize());
      this.applySelection();
   }

   /** Selects patterns before the login event's first chat lines arrive. */
   synchronized void selectServer(final String host, final int port) {
      String wantedHost = host == null ? "" : host;
      if (this.currentPort == port && this.currentHost.equalsIgnoreCase(wantedHost)) {
         return;
      }

      this.currentHost = wantedHost;
      this.currentPort = port;
      this.applySelection();
   }

   /** Early chat can arrive before LoginSuccessEvent; use the recorded dial target for those. */
   synchronized void selectConnectionTarget() {
      this.selectServer(eml.hooks.BotRuntime.targetHost(), eml.hooks.BotRuntime.targetPort());
   }

   synchronized void clearServer() {
      this.selectServer("", 0);
   }

   private void applySelection() {
      this.selection = this.config.select(this.currentHost, this.currentPort);
      this.getLogger().info("[ChatBox] {} private / {} public pattern(s), server={}, profile={}",
         this.selection.privatePatterns().size(), this.selection.publicPatterns().size(),
         this.serverAddress(), this.selection.profile());
   }

   ChatBoxConfig.Selection selection() {
      return this.selection;
   }

   String serverAddress() {
      return this.currentHost.isBlank() ? "default" : this.currentHost + ":" + this.currentPort;
   }

   String profile() {
      return this.selection.profile();
   }

   File file() {
      return this.file;
   }

   private void seedDefault() {
      if (this.file.isFile()) {
         return;
      }

      try (InputStream template = eml.util.LangTemplates.open(ChatBox.class, "/chatbox/config.yml",
         net.minecraft.client.headless.BotLang.code())) {
         if (template == null) {
            return;
         }

         Files.createDirectories(this.file.getParentFile().toPath());
         Files.copy(template, this.file.toPath());
      } catch (Exception failed) {
         this.getLogger().warn("Could not seed {}", this.file.getName(), failed);
      }
   }
}