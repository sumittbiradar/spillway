package dev.spillway.worker.service;

import org.springframework.http.HttpStatus;

public class WorkerRequestException extends RuntimeException {

    private final HttpStatus status;
    private final String reason;
    private final Integer retryAfterSeconds;

    public WorkerRequestException(HttpStatus status, String reason, String message) {
        this(status, reason, message, null);
    }

    public WorkerRequestException(HttpStatus status, String reason, String message, Integer retryAfterSeconds) {
        super(message);
        this.status = status;
        this.reason = reason;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public HttpStatus status() {
        return status;
    }

    public String reason() {
        return reason;
    }

    public Integer retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
