package dev.spillway.common;

public record EmbedResponse(
        String requestId,
        String workerId,
        String tier,
        int dimension,
        float[] vector,
        double vectorNorm,
        double queueMs,
        double inferenceMs
) {
}
