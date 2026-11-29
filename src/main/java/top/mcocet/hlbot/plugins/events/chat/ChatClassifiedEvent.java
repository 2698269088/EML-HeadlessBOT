package top.mcocet.hlbot.plugins.events.chat;

import top.mcocet.hlbot.chatbox.ChatLine;
import top.mcocet.hlbot.plugins.event.Event;
import top.mcocet.hlbot.plugins.event.HandlerList;

/**
 * Fired after the built-in ChatBox classified an incoming line as private, public or system chat: the
 * vanilla {@code /msg} path, plus whatever the per-server patterns in {@code config/chatbox.yml}
 * recognised. Observation only - the line is already in the inbox ({@code BotApi.chatBox()}) when this
 * fires, and cancelling is not supported. Fires on the client thread, after {@link ChatMessageEvent}.
 */
public class ChatClassifiedEvent extends Event {
   private static final HandlerList HANDLERS = new HandlerList();

   private final ChatLine line;

   public ChatClassifiedEvent(final ChatLine line) {
      this.line = line;
   }

   /** The classified line: channel, sender, full text, extracted body and the server it arrived on. */
   public ChatLine getLine() {
      return this.line;
   }

   @Override
   public HandlerList getHandlers() {
      return HANDLERS;
   }

   public static HandlerList getHandlerList() {
      return HANDLERS;
   }
}