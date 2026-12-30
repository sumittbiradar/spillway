package dev.spillway.worker.model;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OnnxEmbeddingSmokeTest {

    @Test
    void producesNormalizedSemanticEmbeddingsWhenModelPresent() throws Exception {
        Path modelPath = Path.of("../models/model_quantized.onnx");
        Path vocabPath = Path.of("../models/vocab.txt");
        Assumptions.assumeTrue(Files.exists(modelPath) && Files.exists(vocabPath),
                "Model files absent; run scripts/download_model.sh to enable ONNX smoke test");

        try (OnnxEmbeddingEngine engine = new OnnxEmbeddingEngine(modelPath, vocabPath, 256, 2)) {
            var king = engine.embed("king");
            var queen = engine.embed("queen");
            var banana = engine.embed("banana");

            assertEquals(384, king.vector().length);
            assertEquals(1.0, king.vectorNorm(), 1e-4);

            double simKingQueen = OnnxEmbeddingEngine.cosineSimilarity(king.vector(), queen.vector());
            double simKingBanana = OnnxEmbeddingEngine.cosineSimilarity(king.vector(), banana.vector());
            assertTrue(simKingQueen > simKingBanana,
                    "Expected sim(king, queen) > sim(king, banana), got " + simKingQueen + " vs " + simKingBanana);
        }
    }
}
