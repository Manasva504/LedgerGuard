package com.ledgerguard.ledger;

import java.time.OffsetDateTime;

/** One row of the accounts table. {@code balancePaise} is the cached balance, in paise. */
public record Account(
        long id,
        String name,
        AccountType type,
        String currency,
        long balancePaise,
        OffsetDateTime createdAt) {
}
