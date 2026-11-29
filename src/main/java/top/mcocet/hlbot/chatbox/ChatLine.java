package top.mcocet.hlbot.chatbox;

/**
 * One classified chat line, as plain values - the shape every reader of the inbox gets. No game type
 * crosses this boundary, so plugins and built-in features can hold on to lines freely.
 *
 * @param seq            monotonically increasing inbox sequence, shared by all channels
 * @param receivedAtMillis wall-clock receipt time
 * @param channel        what the line was classified as
 * @param sender         the author when one is known (profile name, display name or pattern capture), else null
 * @param text           the full plain-text line, colour codes stripped, decoration included
 * @param body           the message body with the decoration/prefix removed when a pattern extracted one,
 *                       otherwise the same as {@code text}
 * @param server         the host:port the line arrived on, or "default" before the first connect
 */
public record ChatLine(
   long seq,
   long receivedAtMillis,
   Channel channel,
   String sender,
   String text,
   String body,
   String server
) {
   /** What a line is: a private message, public chat, or anything else the server sent as system chat. */
   public enum Channel {
      PRIVATE,
      PUBLIC,
      SYSTEM
   }
}