package dev.spillway.worker.config;

import dev.spillway.common.ApiConstants;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "spillway.worker")
public record WorkerProperties(
        String workerId,
        String tier,
        String modelName,
        String modelPath,
        String vocabPath,
        int maxSequenceLength,
        int intraOpThreads,
        int maxConcurrency,
        int maxQueueDepth,
        long maxQueueWaitMs,
        int maxTextChars,
        boolean warmupEnabled,
        long shutdownDrainMs
) {
    public WorkerProperties {
        workerId = (workerId == null || workerId.isBlank()) ? "worker-local" : workerId;
        tier = (tier == null || tier.isBlank()) ? "local" : tier;
        modelName = (modelName == null || modelName.isBlank()) ? "all-MiniLM-L6-v2-int8" : modelName;
        modelPath = (modelPath == null || modelPath.isBlank()) ? "models/model_quantized.onnx" : modelPath;
        vocabPath = (vocabPath == null || vocabPath.isBlank()) ? "models/vocab.txt" : vocabPath;
        maxSequenceLength = maxSequenceLength <= 0 ? 256 : maxSequenceLength;
        intraOpThreads = intraOpThreads <= 0 ? 2 : intraOpThreads;
        maxConcurrency = maxConcurrency <= 0 ? 2 : maxConcurrency;
        maxQueueDepth = maxQueueDepth < 0 ? 16 : maxQueueDepth;
        maxQueueWaitMs = maxQueueWaitMs <= 0 ? 250 : maxQueueWaitMs;
        maxTextChars = maxTextChars <= 0 ? ApiConstants.DEFAULT_MAX_TEXT_CHARS : maxTextChars;
        shutdownDrainMs = shutdownDrainMs <= 0 ? 5000 : shutdownDrainMs;
    }
}
