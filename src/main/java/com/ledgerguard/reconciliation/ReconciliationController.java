package com.ledgerguard.reconciliation;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * GET /admin/reconciliation: runs the reconciliation and returns its report. Always HTTP 200;
 * {@code "clean": false} in the body signals a problem. Read-only.
 *
 * <p>No authentication in M1: the app listens on 127.0.0.1 only (server.address). This endpoint
 * exposes account IDs and balances, so it must be protected before the app is deployed anywhere.
 */
@RestController
public class ReconciliationController {

    private final ReconciliationService reconciliation;

    public ReconciliationController(ReconciliationService reconciliation) {
        this.reconciliation = reconciliation;
    }

    @GetMapping("/admin/reconciliation")
    public ReconciliationReport reconcile() {
        return reconciliation.reconcile();
    }
}
