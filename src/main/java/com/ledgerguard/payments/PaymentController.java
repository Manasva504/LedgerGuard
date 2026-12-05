package com.ledgerguard.payments;

import com.ledgerguard.api.ApiException;
import com.ledgerguard.api.ErrorCode;
import com.ledgerguard.payments.PaymentService.PaymentResult;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * POST /payments (Idempotency-Key header required) and GET /payments/{id}.
 *
 * <p>Checks, in order, before any database access: Content-Type (415), the Idempotency-Key header (400),
 * the JSON body (400). A request that fails them stores nothing, so its key stays unused.
 */
@RestController
public class PaymentController {

    public static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    /** Sent, with the value "true", only on a response replayed from storage. */
    public static final String IDEMPOTENT_REPLAYED = "Idempotent-Replayed";

    private final PaymentService service;

    public PaymentController(PaymentService service) {
        this.service = service;
    }

    @PostMapping(path = "/payments", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<byte[]> create(HttpServletRequest http, @RequestBody(required = false) byte[] body) {
        String key = idempotencyKey(http);
        PaymentRequest request = PaymentRequest.parse(body);

        PaymentResult result = service.create(key, request);

        // The stored string's bytes, so the first response and every replay are identical.
        ResponseEntity.BodyBuilder response = ResponseEntity.status(result.status())
                .location(URI.create("/payments/" + result.paymentId()))
                .contentType(MediaType.APPLICATION_JSON);
        if (result.replayed()) {
            response.header(IDEMPOTENT_REPLAYED, "true");
        }
        return response.body(result.body().getBytes(StandardCharsets.UTF_8));
    }

    @GetMapping("/payments/{id}")
    public Payment get(@PathVariable("id") long id) {
        return service.find(id).orElseThrow(() -> new ApiException(ErrorCode.PAYMENT_NOT_FOUND,
                "Payment " + id + " does not exist.", Map.of("paymentId", id)));
    }

    /** Exactly one header value, 16-64 characters from [A-Za-z0-9_-]. Keys are case-sensitive. */
    private static String idempotencyKey(HttpServletRequest http) {
        List<String> values = Collections.list(http.getHeaders(IDEMPOTENCY_KEY));
        if (values.isEmpty()) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_MISSING, "The Idempotency-Key header is required.");
        }
        if (values.size() != 1 || !IdempotencyStore.KEY_FORMAT.matcher(values.get(0)).matches()) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_INVALID,
                    "The Idempotency-Key header must be one value of 16 to 64 characters from A-Z, a-z, 0-9, _ and -.",
                    Map.of("rule", "16-64 chars [A-Za-z0-9_-]"));
        }
        return values.get(0);
    }
}
