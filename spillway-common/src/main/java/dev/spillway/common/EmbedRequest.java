package dev.spillway.common;

public record EmbedRequest(
        String text,
        String priority,
        Integer timeoutMs,
        Boolean returnVector
) {
    public boolean shouldReturnVector() {
        return returnVector == null || returnVector;
    }

    public int effectiveTimeoutMs() {
        return (timeoutMs == null || timeoutMs <= 0) ? ApiConstants.DEFAULT_TIMEOUT_MS : timeoutMs;
    }
}
