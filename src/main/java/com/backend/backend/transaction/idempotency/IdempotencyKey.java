package com.backend.backend.transaction.idempotency;

import java.time.LocalDateTime;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class IdempotencyKey {
        private String userId;
        private String idempotencyKey;
        private String requestHash;
        private String transactionReferenceId;
        private LocalDateTime createdAt;
        private LocalDateTime expiresAt;
}
