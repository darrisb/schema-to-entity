package com.example.dynamicmeta.data;

/** Raised when a related query hop has no declared or confirmed relationship. */
public final class MissingLinkException extends IllegalArgumentException {

    private final String source;
    private final String entity;
    private final String column;

    public MissingLinkException(String source, String entity, String column,
                                String message, Throwable cause) {
        super(message, cause);
        this.source = source;
        this.entity = entity;
        this.column = column;
    }

    public String source() {
        return source;
    }

    public String entity() {
        return entity;
    }

    public String column() {
        return column;
    }
}
