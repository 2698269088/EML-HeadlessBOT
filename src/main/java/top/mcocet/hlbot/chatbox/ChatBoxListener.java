package top.mcocet.hlbot.chatbox;

import java.util.List;
import java.util.regex.Pattern;
import top.mcocet.hlbot.plugins.BotPlugins;
import top.mcocet.hlbot.plugins.event.EventHandler;
import top.mcocet.hlbot.plugins.event.EventPriority;
import top.mcocet.hlbot.plugins.event.Listener;
import top.mcocet.hlbot.plugins.events.chat.ChatClassifiedEvent;
import top.mcocet.hlbot.plugins.events.chat.ChatMessageEvent;
import top.mcocet.hlbot.plugins.events.connection.DisconnectEvent;
import top.mcocet.hlbot.plugins.events.connection.LoginSuccessEvent;

/**
 * Chat event → classified line. Runs at {@link EventPriority#MONITOR} so classification only observes,
 * and every handler swallows exceptions: a broken pattern must never break the bot's own chat path.
 *
 * <p>Classification order: the vanilla path decides first ({@code Kind.PRIVATE} is a real /msg,
 * {@code Kind.PUBLIC} is player chat); system lines then run the selected server profile's private
 * patterns, then its public patterns, and stay SYSTEM when nothing matches. That is what catches the
 * servers that deliver whispers as plain system text.
 */
public final class ChatBoxListener implements Listener {
   private static final Pattern COLOR_CODE = Pattern.compile("(?i)§[0-9a-fk-or]");

   private final ChatBox box;

   public ChatBoxListener(final ChatBox box) {
      this.box = box;
   }

   @EventHandler(priority = EventPriority.MONITOR)
   public void onChat(final ChatMessageEvent event) {
      try {
         ChatBoxConfig.Selection selection = this.box.selection();
         if (!selection.enabled()) {
            return;
         }

         ChatMessageEvent.Kind kind = event.getKind();
         if (kind == ChatMessageEvent.Kind.OVERLAY || kind == ChatMessageEvent.Kind.TITLE) {
            return;
         }

         this.box.selectConnectionTarget();
         String text = strip(event.getMessage());
         String server = this.box.serverAddress();
         ChatLine line;

         if (kind == ChatMessageEvent.Kind.PRIVATE) {
            // A real /msg: the sender comes from the chat type binding; a pattern may still strip the
            // "X whispers to you:" decoration off the body.
            ChatPattern.Match match = firstMatch(selection.privatePatterns(), text);
            String body = match != null ? match.body() : text;
            line = this.box.inbox().add(ChatLine.Channel.PRIVATE, event.getSenderName(), text, body, server);
         } else if (kind == ChatMessageEvent.Kind.PUBLIC) {
            ChatPattern.Match match = firstMatch(selection.publicPatterns(), text);
            String body = match != null ? match.body() : text;
            line = this.box.inbox().add(ChatLine.Channel.PUBLIC, event.getSenderName(), text, body, server);
         } else {
            ChatPattern.Match privateMatch = firstMatch(selection.privatePatterns(), text);
            if (privateMatch != null) {
               line = this.box.inbox().add(ChatLine.Channel.PRIVATE, privateMatch.sender(), text, privateMatch.body(), server);
            } else {
               ChatPattern.Match publicMatch = firstMatch(selection.publicPatterns(), text);
               if (publicMatch != null) {
                  String sender = publicMatch.sender() != null ? publicMatch.sender() : event.getSenderName();
                  line = this.box.inbox().add(ChatLine.Channel.PUBLIC, sender, text, publicMatch.body(), server);
               } else {
                  line = this.box.inbox().add(ChatLine.Channel.SYSTEM, null, text, text, server);
               }
            }
         }

         BotPlugins.fire(new ChatClassifiedEvent(line));
      } catch (RuntimeException ignored) {
         // Classification must never break the chat path.
      }
   }

   @EventHandler(priority = EventPriority.MONITOR)
   public void onLogin(final LoginSuccessEvent event) {
      try {
         this.box.selectServer(event.getHost(), event.getPort());
      } catch (RuntimeException ignored) {
         // Server selection is best-effort.
      }
   }

   @EventHandler(priority = EventPriority.MONITOR)
   public void onDisconnect(final DisconnectEvent event) {
      try {
         this.box.clearServer();
      } catch (RuntimeException ignored) {
         // Reset is best-effort.
      }
   }

   private static ChatPattern.Match firstMatch(final List<ChatPattern> patterns, final String text) {
      for (ChatPattern pattern : patterns) {
         ChatPattern.Match match = pattern.match(text);
         if (match != null) {
            return match;
         }
      }
      return null;
   }

   private static String strip(final String text) {
      return text == null ? "" : COLOR_CODE.matcher(text).replaceAll("");
   }
}