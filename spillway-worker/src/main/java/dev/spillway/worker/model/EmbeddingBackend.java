package dev.spillway.worker.model;

/**
 * Narrow abstraction over the embedding runtime so WorkerInferenceService can be
 * tested deterministically without loading native ONNX libraries or model weights.
 */
public interface EmbeddingBackend extends AutoCloseable {

    OnnxEmbeddingEngine.EmbeddingResult embed(String text) throws Exception;

    double coldLoadMs();

    @Override
    void close() throws Exception;
}
