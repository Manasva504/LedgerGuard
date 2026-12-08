package com.ledgerguard.risk;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** fallback-v1 at its boundaries (D7). Columns: amount, source balance, receiver's POSTED count -> band, code. */
class FallbackRulesTest {

    @ParameterizedTest(name = "{0} of {1}, payee paid {2} times -> {3} {4}")
    @CsvSource(textBlock = """
            9999999,   100000000, 5, ALLOW,   -
            10000000,  100000000, 5, REVIEW,  LARGE_AMOUNT
            10000000,  10000000,  0, REVIEW,  LARGE_AMOUNT
            500,       500,       0, DECLINE, EMPTIES_ACCOUNT_TO_NEW_PAYEE
            500,       500,       1, REVIEW,  MOST_OF_BALANCE
            9001,      10001,     3, REVIEW,  MOST_OF_BALANCE
            9000,      10001,     3, ALLOW,   -
            9000,      10000,     0, REVIEW,  MOST_OF_BALANCE
            8999,      10000,     0, ALLOW,   -
            1,         9223372036854775807, 0, ALLOW, -
            2550,      10000,     0, ALLOW,   -
            """)
    void decides(long amount, long balance, long priorCount, RiskBand band, String code) {
        RiskDecision decision = FallbackRules.decide(new RiskFacts(amount, balance, 0, 14, priorCount),
                FallbackReason.TIMEOUT, "no response within 150 ms");

        assertThat(decision.band()).isEqualTo(band);
        assertThat(decision.reasonCodes().stream().map(ReasonCode::code).toList())
                .isEqualTo(code.equals("-") ? java.util.List.of() : java.util.List.of(code));
        assertThat(decision.decidedBy()).isEqualTo(DecidedBy.FALLBACK);
        assertThat(decision.score()).isNull();
        assertThat(decision.fallbackReason()).isEqualTo(FallbackReason.TIMEOUT);
    }
}
