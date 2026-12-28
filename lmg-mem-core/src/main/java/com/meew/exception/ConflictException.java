package com.meew.exception;

import java.util.List;

/**
 * Version conflict (optimistic lock) or destroy blocked by dependents; mapped to HTTP 409.
 * Carries the dependent mem_id list for the destroy-blocked case ({error, dependents}).
 */
public class ConflictException extends RuntimeException {

    private final List<String> dependents;

    public ConflictException(String message, List<String> dependents) {
        super(message);
        this.dependents = dependents == null ? List.of() : dependents;
    }

    /** 无 dependents 变体（乐观锁版本冲突等非级联场景）。 */
    public ConflictException(String message) {
        this(message, null);
    }

    public List<String> dependents() {
        return dependents;
    }
}
