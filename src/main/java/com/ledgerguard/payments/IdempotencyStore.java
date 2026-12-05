package com.ledgerguard.payments;

import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * SQL for the idempotency_keys table (D5). Every method must run inside the payment's transaction.
 *
 * <p>Concurrency: {@link #lock} takes a transaction-scoped advisory lock on the key, so requests with the
 * same key run one after another; the second sees the first's committed record and replays it. The table's
 * primary key is the backstop: if two requests with the same key ever got past the lock, the second insert
 * would fail and roll back its whole transaction, postings included.
 */
@Repository
public class IdempotencyStore {

    /** Same rule as the CHECK constraint in V3__payments.sql. */
    public static final Pattern KEY_FORMAT = Pattern.compile("[A-Za-z0-9_-]{16,64}");

    /** The response stored for a key, with the hash of the request it answered. */
    public record StoredResponse(byte[] requestHash, long paymentId, int status, String body) {
    }

    private final JdbcClient jdbc;

    public IdempotencyStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Waits until no other transaction holds this key, then holds it until this transaction ends. Waiting is
     * bounded by the transaction's lock_timeout. A hash collision between two different keys only makes them
     * wait for each other; it cannot mix up their records.
     */
    void lock(String key) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
                .param("key", key)
                .query((rs, rowNum) -> Boolean.TRUE)
                .single();
    }

    Optional<StoredResponse> find(String key) {
        return jdbc.sql("SELECT request_hash, payment_id, response_status, response_body FROM idempotency_keys"
                        + " WHERE idempotency_key = :key")
                .param("key", key)
                .query((rs, rowNum) -> new StoredResponse(rs.getBytes("request_hash"), rs.getLong("payment_id"),
                        rs.getInt("response_status"), rs.getString("response_body")))
                .optional();
    }

    void save(String key, byte[] requestHash, long paymentId, int status, String body) {
        jdbc.sql("INSERT INTO idempotency_keys (idempotency_key, request_hash, payment_id, response_status,"
                        + " response_body) VALUES (:key, :hash, :payment, :status, :body)")
                .param("key", key)
                .param("hash", requestHash)
                .param("payment", paymentId)
                .param("status", status)
                .param("body", body)
                .update();
    }
}
