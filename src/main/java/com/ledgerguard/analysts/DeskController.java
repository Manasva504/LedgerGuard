package com.ledgerguard.analysts;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.ledgerguard.api.JsonBody;
import com.ledgerguard.payments.ReviewController;
import java.net.URI;
import java.util.List;
import java.util.Set;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The analysts' desk (M4b):
 * <ul>
 *   <li>GET and POST /admin/analysts, GET /admin/analysts/{id}, POST /admin/analysts/{id}/duty and
 *       GET /admin/analysts/{id}/cases;</li>
 *   <li>GET /admin/reviews (the cases in REVIEW, most urgent first, with their assignees),
 *       POST /admin/reviews/{id}/reassign, POST /admin/reviews/{id}/extend and GET /admin/reviews/{id}/assignments;</li>
 *   <li>GET /admin/assignments/recent, for the dashboard's log.</li>
 * </ul>
 * Approve and decline are in {@link ReviewController}. No authentication, like every admin endpoint: the app listens
 * on 127.0.0.1 only, and every POST requires application/json (see ReviewController).
 */
@RestController
public class DeskController {

    /** An analyst after a change, and the cases that changed hands because of it. */
    @JsonPropertyOrder({"analyst", "moves"})
    public record AnalystChange(AnalystView analyst, List<Move> moves) {
    }

    private final DeskService desk;
    private final DeskQueries queries;

    public DeskController(DeskService desk, DeskQueries queries) {
        this.desk = desk;
        this.queries = queries;
    }

    @GetMapping("/admin/analysts")
    public DeskQueries.Analysts analysts() {
        return queries.analysts();
    }

    /** {@code {"name":"Kiran","maxOpenCases":5,"onDuty":true}}; maxOpenCases and onDuty are optional. */
    @PostMapping(path = "/admin/analysts", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<AnalystChange> addAnalyst(@RequestBody(required = false) byte[] body) {
        JsonBody json = JsonBody.parse(body, Set.of("name", "maxOpenCases", "onDuty"));
        String name = json.requiredString("name", ReviewController.MAX_ANALYST_LENGTH);
        Long max = json.optionalLong("maxOpenCases", 1, 100, "must be between 1 and 100",
                desk.properties().defaultMaxOpenCases());
        Boolean onDuty = json.optionalBoolean("onDuty", true);
        json.throwIfInvalid();
        DeskService.Added added = desk.addAnalyst(name, max.intValue(), onDuty);
        return ResponseEntity.created(URI.create("/admin/analysts/" + added.analystId()))
                .body(new AnalystChange(queries.analyst(added.analystId()), added.moves()));
    }

    @GetMapping("/admin/analysts/{id}")
    public AnalystView analyst(@PathVariable("id") long id) {
        return queries.analyst(id);
    }

    /** {@code {"onDuty":false}}: off duty hands their open cases over (OFF_DUTY), or queues them. */
    @PostMapping(path = "/admin/analysts/{id}/duty", consumes = MediaType.APPLICATION_JSON_VALUE)
    public AnalystChange duty(@PathVariable("id") long id, @RequestBody(required = false) byte[] body) {
        JsonBody json = JsonBody.parse(body, Set.of("onDuty"));
        Boolean onDuty = json.requiredBoolean("onDuty");
        json.throwIfInvalid();
        List<Move> moves = desk.setDuty(id, onDuty);
        return new AnalystChange(queries.analyst(id), moves);
    }

    @GetMapping("/admin/analysts/{id}/cases")
    public DeskQueries.Cases cases(@PathVariable("id") long id) {
        return queries.cases(id);
    }

    @GetMapping("/admin/reviews")
    public DeskQueries.Reviews reviews() {
        return queries.reviews();
    }

    /** {@code {"to":"Ravi","supervisor":"Meera"}}: moves an assigned or queued case to Ravi (MANUAL). */
    @PostMapping(path = "/admin/reviews/{id}/reassign", consumes = MediaType.APPLICATION_JSON_VALUE)
    public DeskService.Reassigned reassign(@PathVariable("id") long id, @RequestBody(required = false) byte[] body) {
        JsonBody json = JsonBody.parse(body, Set.of("to", "supervisor"));
        String to = json.requiredString("to", ReviewController.MAX_ANALYST_LENGTH);
        String supervisor = json.requiredString("supervisor", ReviewController.MAX_ANALYST_LENGTH);
        json.throwIfInvalid();
        return desk.reassign(id, to, supervisor);
    }

    /** {@code {"analyst":"Asha"}}: the assignee adds one lease period, before it expires, at most twice. */
    @PostMapping(path = "/admin/reviews/{id}/extend", consumes = MediaType.APPLICATION_JSON_VALUE)
    public AssignmentView extend(@PathVariable("id") long id, @RequestBody(required = false) byte[] body) {
        return desk.extend(id, ReviewController.analyst(body));
    }

    @GetMapping("/admin/reviews/{id}/assignments")
    public DeskQueries.History history(@PathVariable("id") long id) {
        return queries.history(id);
    }

    @GetMapping("/admin/assignments/recent")
    public DeskQueries.Recent recent(@RequestParam(name = "limit", defaultValue = "30") int limit) {
        return queries.recent(limit);
    }
}
