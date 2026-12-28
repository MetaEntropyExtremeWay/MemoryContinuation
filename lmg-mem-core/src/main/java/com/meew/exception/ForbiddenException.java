package com.meew.exception;

/**
 * Governance veto (lifecycle policy denied the action); mapped to HTTP 403.
 * Distinct from 409: 409 is a state conflict the caller may resolve, 403 is a
 * policy rule that forbids the action outright.
 */
public class ForbiddenException extends RuntimeException {

    public ForbiddenException(String message) {
        super(message);
    }
}
