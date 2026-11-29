package top.mcocet.hlbot.nav.neural;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A tiny fully-connected network: dense input, one or more tanh hidden layers, softmax output. The
 * weights ship as a plain-text resource inside the bot jar, so a planning decision costs a few thousand
 * multiply-adds and no library at all. Trained offline by {@link NavModelTrainer}; nothing here learns at
 * runtime.
 *
 * <p>Text format, one section per line: {@code tiny-net 2}, {@code inputs N}, {@code hidden N[,M...]}
 * (one entry per hidden layer), {@code labels a,b,c}, then {@code w1}/{@code b1}... with space-separated
 * floats, layer by layer (input to first hidden, hidden to hidden, last hidden to outputs). The older
 * {@code tiny-net 1} layout (single {@code hidden N}, four weight lines) is still read.
 */
final class TinyNet {
   final int inputs;
   /** Units per hidden layer, in order; the output layer follows the last one. */
   final int[] hidden;
   final String[] labels;
   /** {@code weights[layer]} is row-major {@code [out][in]}; layer 0 maps inputs to the first hidden layer. */
   final float[][] weights;
   final float[][] biases;

   TinyNet(final int inputs, final int[] hidden, final String[] labels) {
      this.inputs = inputs;
      this.hidden = hidden;
      this.labels = labels;
      int layers = hidden.length + 1;
      this.weights = new float[layers][];
      this.biases = new float[layers][];
      int in = inputs;

      for (int layer = 0; layer < layers; layer++) {
         int out = layer < hidden.length ? hidden[layer] : labels.length;
         this.weights[layer] = new float[out * in];
         this.biases[layer] = new float[out];
         in = out;
      }
   }

   /** A label and its softmax probability. */
   record Prediction(String label, int index, float confidence) {
   }

   Prediction predict(final double[] input) {
      float[] probabilities = probabilities(input);
      int best = 0;

      for (int i = 1; i < probabilities.length; i++) {
         if (probabilities[i] > probabilities[best]) {
            best = i;
         }
      }

      return new Prediction(this.labels[best], best, probabilities[best]);
   }

   float[] probabilities(final double[] input) {
      if (input.length != this.inputs) {
         throw new IllegalArgumentException("expected " + this.inputs + " features, got " + input.length);
      }

      double[] logits = input;
      for (int layer = 0; layer < this.weights.length; layer++) {
         logits = forwardLayer(layer, logits, layer == this.weights.length - 1);
      }

      // Softmax against the max logit for numeric stability.
      int outputs = this.labels.length;
      double max = Double.NEGATIVE_INFINITY;
      for (double logit : logits) {
         max = Math.max(max, logit);
      }

      float[] out = new float[outputs];
      double total = 0.0;

      for (int o = 0; o < outputs; o++) {
         out[o] = (float) Math.exp(logits[o] - max);
         total += out[o];
      }

      for (int o = 0; o < outputs; o++) {
         out[o] /= (float) total;
      }

      return out;
   }

   /** One dense layer: tanh everywhere except on the output layer, which stays linear (logits). */
   private double[] forwardLayer(final int layer, final double[] in, final boolean output) {
      float[] w = this.weights[layer];
      float[] b = this.biases[layer];
      int outCount = b.length;
      double[] out = new double[outCount];

      for (int o = 0; o < outCount; o++) {
         double sum = b[o];
         int base = o * in.length;

         for (int i = 0; i < in.length; i++) {
            sum += w[base + i] * in[i];
         }

         out[o] = output ? sum : Math.tanh(sum);
      }

      return out;
   }

   /** Loads a bundled model, or null when the resource is absent or malformed (the caller then uses rules). */
   static TinyNet load(final String resource) {
      try (InputStream stream = TinyNet.class.getResourceAsStream(resource)) {
         if (stream == null) {
            return null;
         }

         return parse(new InputStreamReader(stream, StandardCharsets.UTF_8));
      } catch (IOException | RuntimeException e) {
         return null;
      }
   }

   static TinyNet parse(final Reader source) throws IOException {
      BufferedReader reader = new BufferedReader(source);
      List<String> lines = new ArrayList<>();

      for (String line = reader.readLine(); line != null; line = reader.readLine()) {
         if (!line.isBlank()) {
            lines.add(line.trim());
         }
      }

      int version = 2;
      if (!lines.isEmpty() && lines.get(0).startsWith("tiny-net")) {
         String header = lines.get(0);
         if ("tiny-net 1".equals(header)) {
            version = 1;
         } else if (!"tiny-net 2".equals(header)) {
            throw new IOException("unsupported model format: " + header);
         }
      }

      int inputs = -1;
      int[] hidden = null;
      String[] labels = null;

      for (String line : lines) {
         if (line.startsWith("inputs ")) {
            inputs = Integer.parseInt(line.substring(7).trim());
         } else if (line.startsWith("hidden ")) {
            String[] parts = line.substring(7).trim().split(",");
            hidden = new int[parts.length];
            for (int i = 0; i < parts.length; i++) {
               hidden[i] = Integer.parseInt(parts[i].trim());
            }
         } else if (line.startsWith("labels ")) {
            labels = line.substring(7).trim().split(",");
         }
      }

      if (inputs <= 0 || hidden == null || hidden.length == 0 || labels == null || labels.length < 2) {
         throw new IOException("model header is incomplete");
      }

      if (version == 1 && hidden.length != 1) {
         throw new IOException("tiny-net 1 holds exactly one hidden layer");
      }

      TinyNet net = new TinyNet(inputs, hidden, labels);

      for (String line : lines) {
         for (int layer = 0; layer < net.weights.length; layer++) {
            // Weight sections are named w1/b1, w2/b2, ... in both formats; tiny-net 1 simply has two layers.
            if (line.startsWith("w" + (layer + 1) + " ")) {
               assign(net.weights[layer], line.substring(("w" + (layer + 1)).length() + 1));
            } else if (line.startsWith("b" + (layer + 1) + " ")) {
               assign(net.biases[layer], line.substring(("b" + (layer + 1)).length() + 1));
            }
         }
      }

      return net;
   }

   private static void assign(final float[] target, final String text) throws IOException {
      String[] parts = text.trim().split("\\s+");

      if (parts.length != target.length) {
         throw new IOException(String.format(Locale.ROOT, "expected %d weights, got %d", target.length, parts.length));
      }

      for (int i = 0; i < parts.length; i++) {
         target[i] = Float.parseFloat(parts[i]);
      }
   }
}
