package com.ledgerguard.payments;

import com.ledgerguard.api.JsonBody;
import java.util.Set;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * The review queue for analysts: GET /admin/reviews, POST /admin/reviews/{id}/approve and /decline, each with
 * the body {@code {"analyst":"Asha"}}.
 *
 * <p>No authentication yet: the analyst's name is self-declared, and the app listens on 127.0.0.1 only. Requiring
 * application/json also stops a web page in the analyst's browser from posting here with a plain form: a
 * cross-site JSON request needs a CORS preflight, which this app does not allow.
 */
@RestController
public class ReviewController {

    /** Same limit as payments.reviewed_by in V4__risk_scoring.sql. */
    static final int MAX_ANALYST_LENGTH = 100;

    private final ReviewService reviews;

    public ReviewController(ReviewService reviews) {
        this.reviews = reviews;
    }

    @GetMapping("/admin/reviews")
    public ReviewService.Queue queue() {
        return reviews.queue();
    }

    @PostMapping(path = "/admin/reviews/{id}/approve", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Payment approve(@PathVariable("id") long id, @RequestBody(required = false) byte[] body) {
        return reviews.approve(id, analyst(body));
    }

    @PostMapping(path = "/admin/reviews/{id}/decline", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Payment decline(@PathVariable("id") long id, @RequestBody(required = false) byte[] body) {
        return reviews.decline(id, analyst(body));
    }

    private static String analyst(byte[] body) {
        JsonBody json = JsonBody.parse(body, Set.of("analyst"));
        String analyst = json.requiredString("analyst", MAX_ANALYST_LENGTH);
        json.throwIfInvalid();
        return analyst;
    }
}
