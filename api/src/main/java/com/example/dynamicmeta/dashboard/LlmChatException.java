package com.example.dynamicmeta.dashboard;

/** Thrown when a chat completions request fails or returns no usable answer. */
public class LlmChatException extends RuntimeException {

    public LlmChatException(String message) {
        super(message);
    }

    public LlmChatException(String message, Throwable cause) {
        super(message, cause);
    }
}
