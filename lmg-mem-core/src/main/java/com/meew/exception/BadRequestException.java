package com.meew.exception;

/** Request fails validation; mapped to HTTP 400 with {error}. */
public class BadRequestException extends RuntimeException {
    public BadRequestException(String message) {
        super(message);
    }
}
