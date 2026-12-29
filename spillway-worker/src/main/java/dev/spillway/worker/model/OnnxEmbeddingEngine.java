package dev.spillway.worker.model;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Wraps an ONNX Runtime session for single-sentence text embeddings using mean pooling and L2 normalization.
 * Thread safety: OrtSession.run() is safe for concurrent calls once initialized.
 */
public final class OnnxEmbeddingEngine implements EmbeddingBackend {

    private static final double NANOS_PER_MS = 1_000_000.0;

    private final OrtEnvironment environment;
    private final OrtSession session;
    private final WordPieceTokenizer tokenizer;
    private final Set<String> inputNames;
    private final String outputName;
    private final double coldLoadMs;

    public OnnxEmbeddingEngine(Path modelPath, Path vocabPath, int maxSequenceLength, int intraOpThreads)
            throws IOException, OrtException {
        long start = System.nanoTime();
        this.tokenizer = new WordPieceTokenizer(vocabPath, maxSequenceLength);
        this.environment = OrtEnvironment.getEnvironment();

        try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
            if (intraOpThreads > 0) {
                options.setIntraOpNumThreads(intraOpThreads);
            }
            this.session = environment.createSession(modelPath.toString(), options);
        }

        this.inputNames = session.getInputNames();
        this.outputName = session.getOutputNames().contains("last_hidden_state")
                ? "last_hidden_state"
                : session.getOutputNames().iterator().next();
        this.coldLoadMs = (System.nanoTime() - start) / NANOS_PER_MS;
    }

    public double coldLoadMs() {
        return coldLoadMs;
    }

    public Set<String> inputNames() {
        return inputNames;
    }

    public String outputName() {
        return outputName;
    }

    public EmbeddingResult embed(String text) throws OrtException {
        long start = System.nanoTime();
        WordPieceTokenizer.EncodedInput encoded = tokenizer.encode(text);
        long[][] ids = new long[][]{encoded.inputIds()};
        long[][] mask = new long[][]{encoded.attentionMask()};
        long[][] types = new long[][]{encoded.tokenTypeIds()};

        OnnxTensor idsTensor = null;
        OnnxTensor maskTensor = null;
        OnnxTensor typesTensor = null;
        OrtSession.Result result = null;

        try {
            Map<String, OnnxTensor> inputs = new HashMap<>(4);
            idsTensor = OnnxTensor.createTensor(environment, ids);
            maskTensor = OnnxTensor.createTensor(environment, mask);
            inputs.put("input_ids", idsTensor);
            inputs.put("attention_mask", maskTensor);

            if (inputNames.contains("token_type_ids")) {
                typesTensor = OnnxTensor.createTensor(environment, types);
                inputs.put("token_type_ids", typesTensor);
            }

            result = session.run(inputs);
            float[][][] hidden = (float[][][]) result.get(outputName).orElseThrow().getValue();
            float[] pooled = meanPoolAndNormalize(hidden[0], encoded.attentionMask());
            double norm = l2Norm(pooled);
            double elapsedMs = (System.nanoTime() - start) / NANOS_PER_MS;
            return new EmbeddingResult(pooled, norm, encoded.inputIds().length, elapsedMs);
        } finally {
            closeQuietly(result);
            closeQuietly(typesTensor);
            closeQuietly(maskTensor);
            closeQuietly(idsTensor);
        }
    }

    private static float[] meanPoolAndNormalize(float[][] tokenVectors, long[] attentionMask) {
        int seqLen = tokenVectors.length;
        int dim = tokenVectors[0].length;
        float[] sum = new float[dim];
        double maskTotal = 0.0;

        for (int t = 0; t < seqLen; t++) {
            if (attentionMask[t] == 0L) {
                continue;
            }
            maskTotal += 1.0;
            float[] row = tokenVectors[t];
            for (int d = 0; d < dim; d++) {
                sum[d] += row[d];
            }
        }

        double denom = Math.max(maskTotal, 1e-9);
        double normSq = 0.0;
        for (int d = 0; d < dim; d++) {
            double mean = sum[d] / denom;
            sum[d] = (float) mean;
            normSq += mean * mean;
        }

        double norm = Math.sqrt(normSq);
        if (norm > 1e-12) {
            for (int d = 0; d < dim; d++) {
                sum[d] = (float) (sum[d] / norm);
            }
        }
        return sum;
    }

    public static double l2Norm(float[] vector) {
        double sumSq = 0.0;
        for (float v : vector) {
            sumSq += (double) v * v;
        }
        return Math.sqrt(sumSq);
    }

    public static double cosineSimilarity(float[] a, float[] b) {
        if (a.length != b.length) {
            throw new IllegalArgumentException("Vector dimension mismatch: " + a.length + " vs " + b.length);
        }
        double dot = 0.0;
        double normA = 0.0;
        double normB = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            normA += (double) a[i] * a[i];
            normB += (double) b[i] * b[i];
        }
        double denom = Math.sqrt(normA) * Math.sqrt(normB);
        return denom == 0.0 ? 0.0 : dot / denom;
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
                // Closing native ONNX buffers during cleanup should not mask the primary outcome.
            }
        }
    }

    @Override
    public void close() throws OrtException {
        session.close();
    }

    public record EmbeddingResult(float[] vector, double vectorNorm, int tokenCount, double inferenceMs) {
    }
}
