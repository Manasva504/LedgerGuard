package com.ledgerguard.payments;

import com.ledgerguard.api.JsonBody;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Set;

/** A validated POST /payments body. */
public record PaymentRequest(long fromAccountId, long toAccountId, long amountPaise) {

    private static final Set<String> FIELDS = Set.of("fromAccountId", "toAccountId", "amountPaise");

    /**
     * Parses and validates the body. Throws MALFORMED_JSON, or VALIDATION_FAILED listing every invalid
     * field. Unknown fields are refused, so nothing the client sent is silently ignored.
     */
    public static PaymentRequest parse(byte[] body) {
        JsonBody json = JsonBody.parse(body, FIELDS);
        Long from = json.requiredId("fromAccountId");
        Long to = json.requiredId("toAccountId");
        Long amount = json.requiredAmountPaise("amountPaise");
        if (from != null && from.equals(to)) {
            json.problem("toAccountId", "must differ from fromAccountId");
        }
        json.throwIfInvalid();
        return new PaymentRequest(from, to, amount);
    }

    /**
     * SHA-256 of the request's meaning, not its bytes: the same values with different whitespace or field
     * order hash the same, so they count as the same request. "v1" names this format; a later version
     * that adds fields (such as a description) changes it deliberately.
     */
    public byte[] hash() {
        String canonical = "POST /payments|v1|from=" + fromAccountId + "|to=" + toAccountId + "|amount=" + amountPaise;
        try {
            return MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }
}
