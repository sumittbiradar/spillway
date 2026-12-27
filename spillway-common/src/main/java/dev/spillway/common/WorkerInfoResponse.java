package dev.spillway.common;

public record WorkerInfoResponse(
        String workerId,
        String tier,
        String modelName,
        int maxConcurrency,
        int maxQueueDepth,
        long maxQueueWaitMs,
        boolean ready,
        double coldLoadMs,
        double warmupMs,
        int inFlight,
        int queueDepth
) {
}
