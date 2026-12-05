package com.example.dynamicmeta.dashboard;

/**
 * Signals that one widget's own query failed when the server ran it (SM-003).
 * The message stays generic — a driver message can name tables or quote SQL,
 * so it is logged redacted instead of returned, exactly as the data API
 * handles its database failures.
 */
public class WidgetQueryException extends RuntimeException {

    public WidgetQueryException(String message, Throwable cause) {
        super(message, cause);
    }
}
