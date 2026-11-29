package top.mcocet.hlbot.chatbox;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The classified chat history: a bounded ring of {@link ChatLine}s with one sequence shared by all
 * channels. This is the public read surface of the feature - {@code BotApi.chatBox()} hands it out, and
 * every method is synchronised, so unlike world reads it is safe from ANY thread (console commands,
 * plugin worker threads, event handlers alike).
 *
 * <p>Lists come back oldest first, like the console capture; a limit keeps the NEWEST matching lines.
 * A limit of zero or less means the whole buffer.
 */
public final class ChatInbox {
   private final ArrayDeque<ChatLine> lines = new ArrayDeque<>();
   private long seq;
   private int capacity = 200;

   /** Resizes the ring, dropping the oldest lines when shrinking. */
   public synchronized void capacity(final int capacity) {
      this.capacity = Math.max(16, Math.min(5000, capacity));
      while (this.lines.size() > this.capacity) {
         this.lines.pollFirst();
      }
   }

   public synchronized int capacity() {
      return this.capacity;
   }

   public synchronized int size() {
      return this.lines.size();
   }

   /** Highest sequence issued so far, for a reader that wants to start from "now". */
   public synchronized long sequence() {
      return this.seq;
   }

   /** Records one classified line and returns it (the same instance the classified event carries). */
   public synchronized ChatLine add(final ChatLine.Channel channel, final String sender,
                                    final String text, final String body, final String server) {
      ChatLine line = new ChatLine(++this.seq, System.currentTimeMillis(), channel, sender,
         text == null ? "" : text, body == null ? "" : body, server == null ? "default" : server);
      this.lines.addLast(line);
      while (this.lines.size() > this.capacity) {
         this.lines.pollFirst();
      }
      return line;
   }

   /** The newest private messages (vanilla /msg plus everything the patterns recognised), oldest first. */
   public synchronized List<ChatLine> privateMessages(final int limit) {
      return filter(ChatLine.Channel.PRIVATE, limit);
   }

   /**
    * The newest private messages from one server, oldest first. {@code server} matches the host prefix of
    * the line's {@code host:port} tag, case-insensitive - e.g. {@code "2b2t.xin"} matches any port. An empty
    * server behaves like {@link #privateMessages(int)}.
    */
   public synchronized List<ChatLine> privateMessagesFrom(final String server, final int limit) {
      String needle = server == null ? "" : server.trim().toLowerCase(Locale.ROOT);
      List<ChatLine> out = new ArrayList<>();
      for (ChatLine line : this.lines) {
         if (line.channel() == ChatLine.Channel.PRIVATE
            && (needle.isEmpty() || line.server().toLowerCase(Locale.ROOT).startsWith(needle))) {
            out.add(line);
         }
      }
      return tail(out, limit);
   }

   /** The newest public chat lines, oldest first. */
   public synchronized List<ChatLine> publicMessages(final int limit) {
      return filter(ChatLine.Channel.PUBLIC, limit);
   }

   /** The newest unclassified system lines, oldest first. */
   public synchronized List<ChatLine> systemMessages(final int limit) {
      return filter(ChatLine.Channel.SYSTEM, limit);
   }

   /** The newest lines of every channel, oldest first. */
   public synchronized List<ChatLine> messages(final int limit) {
      return filter(null, limit);
   }

   /** Lines of every channel issued after {@code afterSeq}, oldest first. */
   public synchronized List<ChatLine> since(final long afterSeq, final int limit) {
      List<ChatLine> out = new ArrayList<>();
      for (ChatLine line : this.lines) {
         if (line.seq() > afterSeq) {
            out.add(line);
         }
      }
      return tail(out, limit);
   }

   private List<ChatLine> filter(final ChatLine.Channel channel, final int limit) {
      List<ChatLine> out = new ArrayList<>();
      for (ChatLine line : this.lines) {
         if (channel == null || line.channel() == channel) {
            out.add(line);
         }
      }
      return tail(out, limit);
   }

   private static List<ChatLine> tail(final List<ChatLine> lines, final int limit) {
      if (limit <= 0 || lines.size() <= limit) {
         return lines;
      }
      return new ArrayList<>(lines.subList(lines.size() - limit, lines.size()));
   }
}