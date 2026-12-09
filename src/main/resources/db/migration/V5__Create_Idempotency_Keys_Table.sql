CREATE TABLE `idempotency_keys` (
  `user_id` varchar(36) NOT NULL,
  `idempotency_key` varchar(100) NOT NULL,
  `request_hash` char(64) NOT NULL,
  `transaction_reference_id` varchar(100) NOT NULL,
  `created_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `expires_at` timestamp NOT NULL,
  PRIMARY KEY (`user_id`, `idempotency_key`),
  KEY `idx_idem_expires_at` (`expires_at`),
  KEY `fk_idem_txn_ref` (`transaction_reference_id`),
  CONSTRAINT `fk_idem_user` FOREIGN KEY (`user_id`) REFERENCES `users` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_idem_txn_ref` FOREIGN KEY (`transaction_reference_id`) REFERENCES `transactions` (`reference_id`),
  CONSTRAINT `chk_idem_key_not_blank` CHECK (CHAR_LENGTH(TRIM(`idempotency_key`)) > 0),
  CONSTRAINT `chk_idem_request_hash_len` CHECK (CHAR_LENGTH(`request_hash`) = 64),
  CONSTRAINT `chk_idem_expires_after_created` CHECK (`expires_at` > `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
