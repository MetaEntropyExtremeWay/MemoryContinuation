package com.meew.exception;

/** Target memory not found; mapped to HTTP 404 with {error}. */
public class NotFoundException extends RuntimeException {
    public NotFoundException(String message) {
        super(message);
    }
}
