package top.mcocet.hlbot.nav.neural;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Offline trainer for the bundled navigation brain. Run from the repository root after changing the
 * expert policy or the features:
 *
 * <pre>
 *   javac -encoding UTF-8 -d build/neural src/main/java/top/mcocet/hlbot/nav/neural/*.java
 *   java -cp build/neural top.mcocet.hlbot.nav.neural.NavModelTrainer
 * </pre>
 *
 * <p>Writes {@code src/main/resources/models/navigation.net}, then reloads it from disk and prints
 * example decisions. {@code verify} as the first argument instead loads the model through the same
 * classpath resource the navigator uses, which is how the packaged jar is checked.
 */
public final class NavModelTrainer {
   private static final Random RANDOM = new Random(20260206L);
   private static final String[] LABELS = {"normal", "wide", "dig", "swim", "fly", "ride", "tunnel", "stop"};
   /** Two hidden layers: enough room for the terrain-shape features to interact with the travel means. */
   private static final int[] HIDDEN = {64, 32};

   record Sample(double[] x, int y) {
   }

   /** What a training run from live experience produced. */
   public record TrainReport(int trips, int samples, double trainAccuracy, double devAccuracy) {
   }

   private NavModelTrainer() {
   }

   public static void main(final String[] args) throws Exception {
      if (args.length > 0 && "verify".equals(args[0])) {
         verify();
         return;
      }

      if (args.length >= 3 && "train".equals(args[0])) {
         TrainReport report = trainFromExperience(Path.of(args[1]), Path.of(args[2]));
         System.out.printf(Locale.ROOT, "[train] trips=%d samples=%d train acc=%.3f dev acc=%.3f -> %s%n",
            report.trips(), report.samples(), report.trainAccuracy(), report.devAccuracy(), args[2]);
         return;
      }

      Path output = Path.of(args.length > 0 ? args[0] : "src/main/resources/models");
      Files.createDirectories(output);
      train(output.resolve("navigation.net"));
   }

   /**
    * The expert the network clones. Means of travel first: the elytra for a very long, safe trip - or a
    * shorter one whose corridor rises and falls like a mountain ridge; a vehicle for a medium trip when
    * one stands nearby (a boat is what a wet corridor wants); swimming when the road ahead is mostly
    * water and nothing better is available. Then the walking styles: digging through ground that is
    * mostly blocked (when the tool price is fair), a wider search for long open ground, boring straight
    * as the last resort, and a clean stop when even digging is forbidden.
    */
   private static String expert(final NavBrain.Situation s) {
      if (s.planFailures() >= 3) {
         return s.digAllowed() ? "tunnel" : "stop";
      }

      if (s.planFailures() >= 1 && (s.openness() < 0.35 || s.corridorBlocked() > 0.4) && s.digAllowed()) {
         return "dig";
      }

      if (s.elytraEquipped() && s.horizontalDistance() > 160.0 && s.corridorHazard() < 0.02) {
         return "fly";
      }

      // A shorter trip over a jagged ridge: wings beat scrambling up and down the whole way.
      if (s.elytraEquipped() && s.horizontalDistance() > 96.0 && s.corridorRise() > 3.0
         && s.corridorHazard() < 0.02) {
         return "fly";
      }

      if (s.vehicleNearby() && s.horizontalDistance() > 48.0 && s.corridorWater() > 0.4) {
         return "ride";
      }

      if (s.vehicleNearby() && s.horizontalDistance() > 64.0 && s.corridorOpenness() > 0.5
         && s.corridorBlocked() < 0.2) {
         return "ride";
      }

      if (s.corridorWater() > 0.3 && s.horizontalDistance() < 160.0) {
         return "swim";
      }

      if (s.hazardRatio() > 0.02 || s.waterRatio() > 0.15 || s.corridorHazard() > 0.02) {
         return "normal";
      }

      // Mostly solid ground ahead: digging beats the detour when the tool price is fair. The threshold
      // sits on the feature's normalisation edge (50 ticks -> 1.0) so the boundary stays sharp.
      if (s.corridorBlocked() > 0.45 && s.digAllowed() && s.corridorDigTicks() < 50.0) {
         return "dig";
      }

      // Uphill into blocked ground: mine the slope instead of circling the hill.
      if (s.signedVertical() > 4.0 && s.corridorBlocked() > 0.35 && s.digAllowed()) {
         return "dig";
      }

      if (s.horizontalDistance() > 96.0 && s.openness() > 0.55 && s.corridorBlocked() < 0.25) {
         return "wide";
      }

      if (s.openness() < 0.2 && s.digAllowed()) {
         return "dig";
      }

      return "normal";
   }

   private static void train(final Path file) throws IOException {
      String[] labels = LABELS;
      List<Sample> train = new ArrayList<>();
      List<Sample> dev = new ArrayList<>();
      List<Sample> all = expertSamples(18000, labels);

      for (int i = 0; i < all.size(); i++) {
         (i % 10 == 0 ? dev : train).add(all.get(i));
      }

      TinyNet net = new TinyNet(NavBrain.features(examples().get(0)).length, HIDDEN, labels);
      initialise(net);
      train(net, train, 800, 0.05, 32);
      System.out.printf(Locale.ROOT, "[nav] train=%d dev=%d, train acc=%.3f, dev acc=%.3f%n",
         train.size(), dev.size(), accuracy(net, train), accuracy(net, dev));
      write(file, net);

      TinyNet reloaded = TinyNet.parse(Files.newBufferedReader(file, StandardCharsets.UTF_8));
      for (NavBrain.Situation s : examples()) {
         TinyNet.Prediction p = reloaded.predict(NavBrain.features(s));
         System.out.printf(Locale.ROOT, "[nav] dist=%.0f open=%.2f waterAhead=%.2f rise=%.0f blocked=%.2f elytra=%b vehicle=%b failures=%d -> %s (%.2f)%n",
            s.horizontalDistance(), s.openness(), s.corridorWater(), s.corridorRise(), s.corridorBlocked(),
            s.elytraEquipped(), s.vehicleNearby(), s.planFailures(), p.label(), p.confidence());
      }
   }

   /**
    * Random situations labelled by the expert; also mixed into live training to prevent forgetting. The
    * mix is one third uniform over the whole feature space, one third concentrated on the rugged medium
    * ranges where the ride/dig/fly boundaries meet, and one third jittered around the hand-picked
    * {@link #examples()} - the anchor points whose neighbourhoods carry the priority order between rules.
    */
   private static List<Sample> expertSamples(final int count, final String[] labels) {
      List<Sample> samples = new ArrayList<>();
      List<NavBrain.Situation> anchors = examples();

      for (int i = 0; i < count; i++) {
         int pick = i % 3;
         NavBrain.Situation s = pick == 0 ? uniformSituation()
            : pick == 1 ? ruggedSituation()
            : jittered(anchors.get(RANDOM.nextInt(anchors.size())));
         samples.add(new Sample(NavBrain.features(s), List.of(labels).indexOf(expert(s))));
      }

      return samples;
   }

   /** A small shake around a hand-picked example, so the network learns which rule wins near it. */
   private static NavBrain.Situation jittered(final NavBrain.Situation s) {
      return new NavBrain.Situation(
         Math.max(0.0, s.horizontalDistance() + RANDOM.nextGaussian() * 25.0),
         Math.max(0.0, s.verticalDistance() + RANDOM.nextGaussian() * 4.0),
         RANDOM.nextDouble() < 0.9 ? s.targetUnloaded() : !s.targetUnloaded(),
         Math.max(0, s.replans() + RANDOM.nextInt(3) - 1),
         clamp01(s.openness() + RANDOM.nextGaussian() * 0.1),
         clamp01(s.hazardRatio() + RANDOM.nextGaussian() * 0.01),
         clamp01(s.waterRatio() + RANDOM.nextGaussian() * 0.04),
         Math.max(0, s.planFailures() + RANDOM.nextInt(3) - 1),
         RANDOM.nextDouble() < 0.9 ? s.digAllowed() : !s.digAllowed(),
         Math.max(0, s.lastPathLength() + (int) (RANDOM.nextGaussian() * 15.0)),
         RANDOM.nextDouble() < 0.9 ? s.elytraEquipped() : !s.elytraEquipped(),
         RANDOM.nextDouble() < 0.9 ? s.vehicleNearby() : !s.vehicleNearby(),
         clamp01(s.corridorOpenness() + RANDOM.nextGaussian() * 0.1),
         clamp01(s.corridorWater() + RANDOM.nextGaussian() * 0.08),
         clamp01(s.corridorHazard() + RANDOM.nextGaussian() * 0.01),
         Math.max(0.0, s.corridorRise() + RANDOM.nextGaussian() * 1.0),
         clamp01(s.corridorBlocked() + RANDOM.nextGaussian() * 0.08),
         Math.max(0.0, s.corridorDigTicks() + RANDOM.nextGaussian() * 8.0),
         s.signedVertical() + RANDOM.nextGaussian() * 5.0,
         clamp01(s.roughness() + RANDOM.nextGaussian() * 0.08)
      );
   }

   private static double clamp01(final double value) {
      return Math.max(0.0, Math.min(1.0, value));
   }

   /** Anywhere in the feature space: keeps the broad, easy regions honest. */
   private static NavBrain.Situation uniformSituation() {
      return new NavBrain.Situation(
         RANDOM.nextDouble() * 400.0,
         RANDOM.nextDouble() * 40.0,
         RANDOM.nextBoolean(),
         RANDOM.nextInt(5),
         RANDOM.nextDouble(),
         RANDOM.nextDouble() * 0.08,
         RANDOM.nextDouble() * 0.4,
         RANDOM.nextInt(5),
         RANDOM.nextDouble() < 0.8,
         RANDOM.nextInt(120),
         RANDOM.nextDouble() < 0.4,
         RANDOM.nextDouble() < 0.4,
         RANDOM.nextDouble(),
         RANDOM.nextDouble() * 0.7,
         RANDOM.nextDouble() * 0.08,
         RANDOM.nextInt(9),
         RANDOM.nextDouble() * 0.7,
         RANDOM.nextDouble() * 80.0,
         (RANDOM.nextDouble() * 2.0 - 1.0) * 40.0,
         RANDOM.nextDouble()
      );
   }

   /** The rugged middle: medium distances, half-blocked corridors, hills - where the hard boundaries live. */
   private static NavBrain.Situation ruggedSituation() {
      return new NavBrain.Situation(
         40.0 + RANDOM.nextDouble() * 180.0,
         RANDOM.nextDouble() * 30.0,
         RANDOM.nextDouble() < 0.3,
         RANDOM.nextInt(3),
         0.2 + RANDOM.nextDouble() * 0.7,
         RANDOM.nextDouble() * 0.04,
         RANDOM.nextDouble() * 0.25,
         RANDOM.nextInt(4),
         RANDOM.nextDouble() < 0.75,
         RANDOM.nextInt(96),
         RANDOM.nextDouble() < 0.5,
         RANDOM.nextDouble() < 0.5,
         0.15 + RANDOM.nextDouble() * 0.65,
         RANDOM.nextDouble() * 0.5,
         RANDOM.nextDouble() * 0.04,
         RANDOM.nextInt(7),
         RANDOM.nextDouble() * 0.7,
         RANDOM.nextDouble() * 70.0,
         (RANDOM.nextDouble() * 2.0 - 1.0) * 30.0,
         0.25 + RANDOM.nextDouble() * 0.65
      );
   }

   /**
    * Trains a new model from a live experience log (the D/E lines {@link NavExperience} writes). Only
    * trips that ended in an arrival contribute samples - the file is behavioural cloning of what WORKED,
    * not a record of what to avoid. Decisions made by a successful rescue count double, and a matching
    * number of expert samples is mixed in so the model does not forget the basics after a handful of
    * trips. The dev split is by trip, never sharing one trip between train and dev. Decision lines from
    * an older build (different feature count) are skipped, not fatal.
    */
   public static TrainReport trainFromExperience(final Path experience, final Path output) throws IOException {
      java.util.Map<Long, List<String[]>> decisions = new java.util.LinkedHashMap<>();
      java.util.Map<Long, String> outcomes = new java.util.HashMap<>();

      for (String line : Files.readAllLines(experience, StandardCharsets.UTF_8)) {
         if (line.isBlank()) {
            continue;
         }

         String[] parts = line.split("\t");

         if (parts.length >= 4 && "D".equals(parts[0])) {
            decisions.computeIfAbsent(Long.parseLong(parts[1]), key -> new ArrayList<>()).add(parts);
         } else if (parts.length >= 3 && "E".equals(parts[0])) {
            outcomes.put(Long.parseLong(parts[1]), parts[2]);
         }
      }

      List<Sample> train = new ArrayList<>();
      List<Sample> dev = new ArrayList<>();
      int trips = 0;
      int index = 0;
      int skipped = 0;

      for (java.util.Map.Entry<Long, List<String[]>> entry : decisions.entrySet()) {
         index++;

         if (!"arrived".equals(outcomes.get(entry.getKey()))) {
            continue;
         }

         trips++;
         List<Sample> target = index % 10 == 0 ? dev : train;

         for (String[] d : entry.getValue()) {
            double[] features = new double[d.length - 4];
            for (int i = 4; i < d.length; i++) {
               features[i - 4] = Double.parseDouble(d[i]);
            }

            if (features.length != NavBrain.FEATURES) {
               // Recorded by an older build with a different feature set; nothing to learn from it here.
               skipped++;
               continue;
            }

            int y = List.of(LABELS).indexOf(d[3]);
            if (y < 0) {
               continue;
            }

            Sample sample = new Sample(features, y);
            target.add(sample);

            if ("rescue".equals(d[2])) {
               target.add(sample);
            }
         }
      }

      if (skipped > 0) {
         System.out.println("[train] skipped " + skipped + " decision line(s) from an older feature set");
      }

      if (train.size() < 20) {
         int decisionLines = decisions.values().stream().mapToInt(List::size).sum();
         throw new IOException("not enough successful experience: " + train.size() + " sample(s) from " + trips
            + " arrived trip(s); the log has " + decisionLines + " decision line(s) and " + outcomes.size()
            + " outcome line(s). Turn on 'goto neural on' and 'goto neural record on', then let some trips"
            + " actually ARRIVE (failed or manually stopped trips are not training samples)");
      }

      train.addAll(expertSamples(Math.max(500, train.size()), LABELS));
      TinyNet net = new TinyNet(train.get(0).x().length, HIDDEN, LABELS);
      initialise(net);
      train(net, train, 300, 0.03, 32);
      double trainAccuracy = accuracy(net, train);
      double devAccuracy = dev.isEmpty() ? trainAccuracy : accuracy(net, dev);
      write(output, net);
      return new TrainReport(trips, train.size(), trainAccuracy, devAccuracy);
   }

   private static List<NavBrain.Situation> examples() {
      return List.of(
         // Long, open, safe, wings on: fly.
         new NavBrain.Situation(300, 5, true, 0, 0.8, 0.0, 0.0, 0, true, 0, true, false, 0.8, 0.0, 0.0, 1, 0.05, 0.0, 5, 0.1),
         // Same trip without wings: a wider walk.
         new NavBrain.Situation(300, 5, true, 0, 0.8, 0.0, 0.0, 0, true, 0, false, false, 0.8, 0.0, 0.0, 1, 0.05, 0.0, 5, 0.1),
         // A river crossing with a boat at hand: ride.
         new NavBrain.Situation(80, 2, false, 0, 0.5, 0.0, 0.1, 0, true, 0, false, true, 0.4, 0.6, 0.0, 0, 0.1, 0.0, 0, 0.2),
         // A river crossing without one: swim.
         new NavBrain.Situation(80, 2, false, 0, 0.5, 0.0, 0.1, 0, true, 0, false, false, 0.4, 0.6, 0.0, 0, 0.1, 0.0, 0, 0.2),
         // Medium trip on open ground with a horse nearby: ride.
         new NavBrain.Situation(90, 3, false, 0, 0.7, 0.0, 0.0, 0, true, 0, false, true, 0.7, 0.0, 0.0, 0, 0.1, 0.0, 2, 0.15),
         // Short walk: normal.
         new NavBrain.Situation(20, 3, false, 0, 0.7, 0.0, 0.0, 0, true, 0, false, false, 0.7, 0.0, 0.0, 0, 0.1, 0.0, 1, 0.1),
         // Broken terrain after a failure: dig.
         new NavBrain.Situation(60, 10, false, 1, 0.1, 0.0, 0.0, 1, true, 40, false, false, 0.1, 0.0, 0.0, 2, 0.5, 30.0, 6, 0.7),
         // Planning keeps failing: bore straight, or stop when digging is forbidden.
         new NavBrain.Situation(150, 5, true, 2, 0.3, 0.0, 0.0, 3, true, 60, false, false, 0.3, 0.0, 0.0, 1, 0.3, 20.0, 0, 0.4),
         new NavBrain.Situation(150, 5, true, 2, 0.3, 0.0, 0.0, 3, false, 60, false, false, 0.3, 0.0, 0.0, 1, 0.3, 20.0, 0, 0.4),
         // Long trip with wings but a hazardous corridor: no flight.
         new NavBrain.Situation(300, 5, true, 0, 0.8, 0.0, 0.0, 0, true, 0, true, false, 0.8, 0.0, 0.05, 1, 0.05, 0.0, 0, 0.1),
         // A ridge crossing with wings: fly over it.
         new NavBrain.Situation(120, 20, false, 0, 0.6, 0.0, 0.0, 0, true, 0, true, false, 0.3, 0.0, 0.0, 5, 0.55, 45.0, 12, 0.6),
         // The same ridge without wings: mine through the slope.
         new NavBrain.Situation(120, 20, false, 0, 0.6, 0.0, 0.0, 0, true, 0, false, false, 0.3, 0.0, 0.0, 5, 0.55, 45.0, 12, 0.6)
      );
   }

   /** Loads the model through the same resource path the navigator uses and prints example decisions. */
   private static void verify() {
      NavBrain brain = NavBrain.load();
      System.out.println("[verify] navigation.net loaded=" + (brain != null));

      if (brain == null) {
         return;
      }

      for (NavBrain.Situation s : examples()) {
         System.out.printf(Locale.ROOT, "[verify] dist=%.0f rise=%.0f blocked=%.2f waterAhead=%.2f elytra=%b vehicle=%b failures=%d -> %s%n",
            s.horizontalDistance(), s.corridorRise(), s.corridorBlocked(), s.corridorWater(),
            s.elytraEquipped(), s.vehicleNearby(), s.planFailures(), brain.decide(s));
      }
   }

   // ==================== training loop ====================

   /** He initialisation, layer by layer. Shared with {@link NavPilotTrainer}. */
   static void initialise(final TinyNet net) {
      int in = net.inputs;

      for (int layer = 0; layer < net.weights.length; layer++) {
         double scale = Math.sqrt(2.0 / in);

         for (int i = 0; i < net.weights[layer].length; i++) {
            net.weights[layer][i] = (float) RANDOM.nextGaussian(0.0, scale);
         }

         in = net.biases[layer].length;
      }
   }

   static double accuracy(final TinyNet net, final List<Sample> data) {
      int correct = 0;

      for (Sample sample : data) {
         if (net.predict(sample.x()).index() == sample.y()) {
            correct++;
         }
      }

      return data.isEmpty() ? 0.0 : (double) correct / data.size();
   }

   /** Mini-batch SGD with momentum on softmax cross-entropy, plus a little L2 to keep the weights tame. */
   static void train(final TinyNet net, final List<Sample> data, final int epochs,
                     final double learningRate, final int batchSize) {
      int layers = net.weights.length;
      int outputs = net.labels.length;
      float[][] velocityW = new float[layers][];
      float[][] velocityB = new float[layers][];
      float[][] gradW = new float[layers][];
      float[][] gradB = new float[layers][];

      for (int layer = 0; layer < layers; layer++) {
         velocityW[layer] = new float[net.weights[layer].length];
         velocityB[layer] = new float[net.biases[layer].length];
         gradW[layer] = new float[net.weights[layer].length];
         gradB[layer] = new float[net.biases[layer].length];
      }

      List<Sample> shuffled = new ArrayList<>(data);

      for (int epoch = 0; epoch < epochs; epoch++) {
         Collections.shuffle(shuffled, RANDOM);
         double lr = learningRate / (1.0 + 0.01 * epoch);

         for (int start = 0; start < shuffled.size(); start += batchSize) {
            int end = Math.min(shuffled.size(), start + batchSize);
            for (int layer = 0; layer < layers; layer++) {
               java.util.Arrays.fill(gradW[layer], 0.0f);
               java.util.Arrays.fill(gradB[layer], 0.0f);
            }

            for (int s = start; s < end; s++) {
               Sample sample = shuffled.get(s);

               // Forward pass, keeping every layer's input for the backward one.
               double[][] activations = new double[layers + 1][];
               activations[0] = sample.x();

               for (int layer = 0; layer < layers; layer++) {
                  activations[layer + 1] = forward(net, layer, activations[layer], layer == layers - 1);
               }

               // Softmax cross-entropy gradient at the logits.
               double[] logits = activations[layers];
               double max = Double.NEGATIVE_INFINITY;
               for (double logit : logits) {
                  max = Math.max(max, logit);
               }

               double[] dz = new double[outputs];
               double total = 0.0;

               for (int o = 0; o < outputs; o++) {
                  dz[o] = Math.exp(logits[o] - max);
                  total += dz[o];
               }

               for (int o = 0; o < outputs; o++) {
                  dz[o] = dz[o] / total - (o == sample.y() ? 1.0 : 0.0);
               }

               // Backward pass, last layer first.
               for (int layer = layers - 1; layer >= 0; layer--) {
                  double[] in = activations[layer];
                  int outCount = gradB[layer].length;

                  for (int o = 0; o < outCount; o++) {
                     int base = o * in.length;
                     for (int i = 0; i < in.length; i++) {
                        gradW[layer][base + i] += (float) (dz[o] * in[i]);
                     }
                     gradB[layer][o] += (float) dz[o];
                  }

                  if (layer > 0) {
                     // Propagate into the previous hidden layer through its tanh.
                     double[] previous = activations[layer];
                     double[] dzPrev = new double[previous.length];

                     for (int h = 0; h < previous.length; h++) {
                        double sum = 0.0;
                        for (int o = 0; o < outCount; o++) {
                           sum += net.weights[layer][o * previous.length + h] * dz[o];
                        }
                        dzPrev[h] = sum * (1.0 - previous[h] * previous[h]);
                     }

                     dz = dzPrev;
                  }
               }
            }

            double scale = 1.0 / (end - start);
            for (int layer = 0; layer < layers; layer++) {
               applyGradients(net.weights[layer], velocityW[layer], gradW[layer], lr, scale);
               applyGradients(net.biases[layer], velocityB[layer], gradB[layer], lr, scale);
            }
         }
      }
   }

   /** The forward pass of one layer; same maths as the runtime, kept local so training can reach the parts. */
   private static double[] forward(final TinyNet net, final int layer, final double[] in, final boolean output) {
      float[] w = net.weights[layer];
      float[] b = net.biases[layer];
      double[] out = new double[b.length];

      for (int o = 0; o < out.length; o++) {
         double sum = b[o];
         int base = o * in.length;

         for (int i = 0; i < in.length; i++) {
            sum += w[base + i] * in[i];
         }

         out[o] = output ? sum : Math.tanh(sum);
      }

      return out;
   }

   private static void applyGradients(final float[] weights, final float[] velocity, final float[] gradient,
                                      final double lr, final double scale) {
      for (int i = 0; i < weights.length; i++) {
         double g = gradient[i] * scale + 1.0e-4 * weights[i];
         velocity[i] = (float) (0.9 * velocity[i] - lr * g);
         weights[i] += velocity[i];
      }
   }

   static void write(final Path file, final TinyNet net) throws IOException {
      try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(file, StandardCharsets.UTF_8))) {
         out.println("tiny-net 2");
         out.println("inputs " + net.inputs);
         StringBuilder hidden = new StringBuilder();
         for (int i = 0; i < net.hidden.length; i++) {
            if (i > 0) {
               hidden.append(',');
            }
            hidden.append(net.hidden[i]);
         }
         out.println("hidden " + hidden);
         out.println("labels " + String.join(",", net.labels));

         for (int layer = 0; layer < net.weights.length; layer++) {
            section(out, "w" + (layer + 1), net.weights[layer]);
            section(out, "b" + (layer + 1), net.biases[layer]);
         }
      }

      System.out.println("[write] " + file + " (" + Files.size(file) + " bytes)");
   }

   private static void section(final PrintWriter out, final String name, final float[] values) {
      out.print(name);
      for (float value : values) {
         out.print(" " + String.format(Locale.ROOT, "%.6g", value));
      }
      out.println();
   }
}
