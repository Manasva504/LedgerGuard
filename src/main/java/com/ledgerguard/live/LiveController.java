package com.ledgerguard.live;

import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * The live dashboard's data: GET /admin/events (server-sent events), GET /admin/stats and GET /admin/risk.
 * The page itself is static, at GET /dashboard. No authentication: the app listens on 127.0.0.1 only.
 */
@RestController
public class LiveController {

    private final LiveEvents events;

    public LiveController(LiveEvents events) {
        this.events = events;
    }

    @GetMapping(path = "/admin/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events() {
        return events.subscribe();
    }

    @GetMapping("/admin/stats")
    public Map<String, Object> stats() {
        return events.stats();
    }

    @GetMapping("/admin/risk")
    public RiskStatus risk() {
        return events.riskStatus();
    }
}
