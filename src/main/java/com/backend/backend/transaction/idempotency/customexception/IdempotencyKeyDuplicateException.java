package com.backend.backend.transaction.idempotency.customexception;

public class IdempotencyKeyDuplicateException extends RuntimeException {
    public IdempotencyKeyDuplicateException(String message, Throwable cause) {
        super(message, cause);
    }

    public IdempotencyKeyDuplicateException(String message) {
        super(message);
    }
}
