package com.ledgerguard.accounts;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.ledgerguard.api.JsonBody;
import com.ledgerguard.ledger.Account;
import com.ledgerguard.ledger.AccountType;
import com.ledgerguard.ledger.LedgerService;
import com.ledgerguard.ledger.TransferResult;
import java.net.URI;
import java.time.Instant;
import java.util.Set;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * POST /accounts, GET /accounts/{id} and POST /accounts/{id}/fund.
 *
 * <p>Funding is admin-style: it creates test money from the FUNDING account and has no authentication
 * and no idempotency key (a retried fund request funds twice). The app listens on 127.0.0.1 only.
 */
@RestController
public class AccountController {

    /** Same limit as accounts.name in V2__ledger_core.sql. */
    static final int MAX_NAME_LENGTH = 200;

    private final LedgerService ledger;

    public AccountController(LedgerService ledger) {
        this.ledger = ledger;
    }

    @JsonPropertyOrder({"id", "name", "type", "currency", "balancePaise", "createdAt"})
    public record AccountResponse(long id, String name, AccountType type, String currency, long balancePaise,
                                  Instant createdAt) {

        static AccountResponse of(Account a) {
            return new AccountResponse(a.id(), a.name(), a.type(), a.currency(), a.balancePaise(),
                    a.createdAt().toInstant());
        }
    }

    @JsonPropertyOrder({"accountId", "amountPaise", "balancePaise", "journalEntryId"})
    public record FundResponse(long accountId, long amountPaise, long balancePaise, long journalEntryId) {
    }

    @PostMapping(path = "/accounts", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<AccountResponse> create(@RequestBody(required = false) byte[] body) {
        JsonBody json = JsonBody.parse(body, Set.of("name"));
        String name = json.requiredString("name", MAX_NAME_LENGTH);
        json.throwIfInvalid();

        AccountResponse account = AccountResponse.of(ledger.createAccount(name));
        return ResponseEntity.created(URI.create("/accounts/" + account.id())).body(account);
    }

    @GetMapping("/accounts/{id}")
    public AccountResponse get(@PathVariable("id") long id) {
        return AccountResponse.of(ledger.getAccount(id));
    }

    @PostMapping(path = "/accounts/{id}/fund", consumes = MediaType.APPLICATION_JSON_VALUE)
    public FundResponse fund(@PathVariable("id") long id, @RequestBody(required = false) byte[] body) {
        JsonBody json = JsonBody.parse(body, Set.of("amountPaise"));
        Long amount = json.requiredAmountPaise("amountPaise");
        json.throwIfInvalid();

        TransferResult result = ledger.fund(id, amount);  // unknown account -> 404, FUNDING itself -> 422
        return new FundResponse(id, amount, result.toBalancePaise(), result.journalEntryId());
    }
}
