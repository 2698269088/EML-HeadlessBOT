package top.mcocet.hlbot.chatbox;

import java.util.List;
import java.util.Locale;
import net.minecraft.client.headless.Commands;
import net.minecraft.client.headless.ConsoleIO;
import net.minecraft.client.headless.HeadlessSession;

/**
 * Console command {@code chatbox}: inspect the classified inbox and reload its patterns. Subcommands:
 *
 * <pre>
 *   chatbox status            show enabled/profile/history size/pattern counts
 *   chatbox reload            re-read chatbox.yml
 *   chatbox private [n]       the newest private messages (default 10)
 *   chatbox public [n]        the newest public chat lines
 *   chatbox system [n]        the newest unclassified system lines
 *   chatbox all [n]           the newest lines of every channel
 * </pre>
 */
public final class ChatBoxCommand implements Commands.Command {
   private final ChatBox box;

   public ChatBoxCommand(final ChatBox box) {
      this.box = box;
   }

   @Override
   public String name() {
      return "chatbox";
   }

   @Override
   public String usage() {
      return "chatbox [status|reload|private [n]|public [n]|system [n]|all [n]]";
   }

   @Override
   public String description() {
      return "classified private/public chat inbox from chatbox.yml";
   }

   @Override
   public void execute(final ConsoleIO io, final HeadlessSession session, final List<String> args) {
      String sub = args.isEmpty() ? "status" : args.get(0).toLowerCase(Locale.ROOT);
      switch (sub) {
         case "status" -> this.status(io);
         case "reload" -> {
            this.box.reload();
            io.print("[chatbox] reloaded");
         }
         case "private" -> this.print(io, this.box.inbox().privateMessages(count(args)));
         case "public" -> this.print(io, this.box.inbox().publicMessages(count(args)));
         case "system" -> this.print(io, this.box.inbox().systemMessages(count(args)));
         case "all" -> this.print(io, this.box.inbox().messages(count(args)));
         default -> io.printError("[chatbox] usage: " + this.usage());
      }
   }

   private void status(final ConsoleIO io) {
      ChatBoxConfig.Selection selection = this.box.selection();
      io.print("[chatbox] enabled=" + selection.enabled()
         + ", history=" + this.box.inbox().size() + "/" + this.box.inbox().capacity()
         + ", privatePatterns=" + selection.privatePatterns().size()
         + ", publicPatterns=" + selection.publicPatterns().size()
         + ", server=" + this.box.serverAddress() + ", profile=" + this.box.profile()
         + ", file=" + (this.box.file() == null ? "-" : this.box.file().getName()));
   }

   private void print(final ConsoleIO io, final List<ChatLine> lines) {
      if (lines.isEmpty()) {
         io.print("[chatbox] no matching messages");
         return;
      }

      for (ChatLine line : lines) {
         io.print("[chatbox] #" + line.seq() + " " + line.channel()
            + " " + (line.sender() == null ? "-" : line.sender()) + ": " + line.body());
      }
   }

   private static int count(final List<String> args) {
      if (args.size() < 2) {
         return 10;
      }
      try {
         return Math.max(1, Integer.parseInt(args.get(1)));
      } catch (NumberFormatException malformed) {
         return 10;
      }
   }
}