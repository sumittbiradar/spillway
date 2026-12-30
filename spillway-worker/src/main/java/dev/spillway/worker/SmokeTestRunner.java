package dev.spillway.worker;

import dev.spillway.worker.model.OnnxEmbeddingEngine;

import java.nio.file.Path;

/**
 * Phase 0 standalone smoke test verifying native ONNX Runtime loading, tokenization,
 * semantic correctness, cold-load cost, and short vs long latency on the local machine.
 */
public final class SmokeTestRunner {

    private SmokeTestRunner() {
    }

    public static void main(String[] args) throws Exception {
        Path modelPath = args.length > 0 ? Path.of(args[0]) : Path.of("models/model_quantized.onnx");
        Path vocabPath = args.length > 1 ? Path.of(args[1]) : Path.of("models/vocab.txt");
        int maxSeqLen = 256;
        int intraOpThreads = 2;

        System.out.printf("JVM: %s (%s)%n", System.getProperty("java.version"), System.getProperty("os.arch"));
        System.out.printf("Loading model: %s%n", modelPath.toAbsolutePath());

        try (OnnxEmbeddingEngine engine = new OnnxEmbeddingEngine(modelPath, vocabPath, maxSeqLen, intraOpThreads)) {
            System.out.printf("Cold load time: %.2f ms%n", engine.coldLoadMs());
            System.out.printf("Inputs: %s | Output: %s%n", engine.inputNames(), engine.outputName());

            // Warmup call so JIT + ONNX arena allocations settle before timing.
            var warmup = engine.embed("warmup request for embedding engine");
            System.out.printf("First (unwarmed) inference: %.2f ms (tokens=%d, dim=%d, norm=%.6f)%n",
                    warmup.inferenceMs(), warmup.tokenCount(), warmup.vector().length, warmup.vectorNorm());

            var king = engine.embed("king");
            var queen = engine.embed("queen");
            var banana = engine.embed("banana");

            double simKingQueen = OnnxEmbeddingEngine.cosineSimilarity(king.vector(), queen.vector());
            double simKingBanana = OnnxEmbeddingEngine.cosineSimilarity(king.vector(), banana.vector());

            System.out.printf("sim(king, queen)  = %.4f%n", simKingQueen);
            System.out.printf("sim(king, banana) = %.4f%n", simKingBanana);
            if (simKingQueen <= simKingBanana) {
                throw new IllegalStateException("Sanity check failed: sim(king, queen) <= sim(king, banana)");
            }

            String shortText = "bounded queues protect tail latency under overload";
            String longText = ("When a model server accepts requests faster than it can process them, "
                    + "unbounded queues absorb incoming work until memory grows and response latency "
                    + "exceeds every client deadline. ").repeat(6);

            double shortAvg = measureAvgMs(engine, shortText, 20);
            double longAvg = measureAvgMs(engine, longText, 20);
            var longSample = engine.embed(longText);
            var shortSample = engine.embed(shortText);

            System.out.printf("Short text (tokens=%d): avg %.2f ms over 20 runs%n",
                    shortSample.tokenCount(), shortAvg);
            System.out.printf("Long text  (tokens=%d): avg %.2f ms over 20 runs%n",
                    longSample.tokenCount(), longAvg);
            System.out.println("PHASE 0 SMOKE TEST PASSED");
        }
    }

    private static double measureAvgMs(OnnxEmbeddingEngine engine, String text, int runs) throws Exception {
        double total = 0.0;
        for (int i = 0; i < runs; i++) {
            total += engine.embed(text).inferenceMs();
        }
        return total / runs;
    }
}
