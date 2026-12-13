package com.example.cheerboard.exception;

public class CheerPostPayloadTooLargeException extends RuntimeException {

    public static final String ERROR_CODE = "CHEER_POST_PAYLOAD_TOO_LARGE";

    private final long maxBytes;

    public CheerPostPayloadTooLargeException(long maxBytes) {
        super("Cheer post request body exceeds the configured limit");
        this.maxBytes = maxBytes;
    }

    public long getMaxBytes() {
        return maxBytes;
    }
}
