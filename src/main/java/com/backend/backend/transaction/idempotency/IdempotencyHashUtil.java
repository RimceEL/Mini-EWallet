package com.backend.backend.transaction.idempotency;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import com.backend.backend.transaction.TransactionType;

public final class IdempotencyHashUtil {

    private IdempotencyHashUtil() {
    }

    public static String computeRequestHash(
            TransactionType type,
            String sourceWalletId,
            String destinationWalletId,
            BigDecimal amount,
            String description) {

        String normalizedType = type == null ? "" : type.name();
        String normalizedSource = sourceWalletId == null ? "" : sourceWalletId.trim();
        String normalizedDest = destinationWalletId == null ? "" : destinationWalletId.trim();
        String normalizedAmount = amount == null ? "" : amount.stripTrailingZeros().toPlainString();
        String normalizedDesc = description == null ? "" : description.trim();

        String canonical = new StringBuilder()
                .append(lengthPrefixed(normalizedType))
                .append(lengthPrefixed(normalizedSource))
                .append(lengthPrefixed(normalizedDest))
                .append(lengthPrefixed(normalizedAmount))
                .append(lengthPrefixed(normalizedDesc))
                .toString();

        return sha256Hex(canonical);
    }

    private static String lengthPrefixed(String value) {
        return value.length() + ":" + value + ";";
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }
}
