package eml.hooks;

import com.mojang.authlib.minecraft.report.AbuseReport;
import com.mojang.datafixers.util.Unit;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.multiplayer.chat.ChatLog;
import net.minecraft.client.multiplayer.chat.LoggedChatEvent;
import net.minecraft.client.multiplayer.chat.report.AbuseReportSender;
import net.minecraft.client.multiplayer.chat.report.ReportType;

/**
 * The "reporting is off" half of the chat-report system, plugged into the client by the
 * {@code Minecraft} constructor donor when {@code bot.yml} leaves {@code chatReporting} at its default.
 *
 * <p>Vanilla builds reporting out of three pieces: a sender that uploads a report, a report environment
 * and a {@link ChatLog} that keeps the last few hundred received and sent messages as evidence. A headless
 * bot gets nothing out of any of them, so the two that can actually collect or transmit data are replaced
 * here: the sender refuses (and reports itself as unavailable, which is what the GUI checks), and the log
 * keeps nothing at all. Combined with the patched {@code sendChatAcknowledgement}, the client never
 * accumulates evidence and never tells the server which messages it has seen - the receipt proof a report
 * is built on.
 *
 * <p>Only used when reporting is disabled; with {@code chatReporting: true} the constructor calls the
 * vanilla factories and this class stays untouched.
 */
public final class BotReporting {
   private BotReporting() {
   }

   /** Never uploads anything: {@link #isEnabled()} is false and {@link #send} fails without touching the net. */
   public static final AbuseReportSender DISABLED_SENDER = new AbuseReportSender() {
      @Override
      public CompletableFuture<Unit> send(final UUID id, final ReportType type, final AbuseReport report) {
         return CompletableFuture.failedFuture(new UnsupportedOperationException("chat reporting is disabled"));
      }

      @Override
      public boolean isEnabled() {
         return false;
      }
   };

   /** Drops every event: a message that was never stored can never become report evidence. */
   public static final class DiscardChatLog extends ChatLog {
      public DiscardChatLog() {
         // Capacity 1 only satisfies the superclass; push() below never writes it.
         super(1);
      }

      @Override
      public void push(final LoggedChatEvent event) {
         // Intentionally empty.
      }
   }
}
