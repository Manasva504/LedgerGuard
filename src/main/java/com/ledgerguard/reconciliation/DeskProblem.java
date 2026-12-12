package com.ledgerguard.reconciliation;

/**
 * Something wrong on the analysts' desk (M4b). {@code problem} is one of:
 * <ul>
 *   <li>{@code MULTIPLE_ACTIVE_ASSIGNMENTS}: the payment has more than one active assignment;</li>
 *   <li>{@code ASSIGNED_NOT_IN_REVIEW}: an active assignment on a payment that is not in REVIEW;</li>
 *   <li>{@code ASSIGNED_TO_OFF_DUTY_ANALYST}: an active assignment held by an analyst who is off duty;</li>
 *   <li>{@code OVER_CAP}: the analyst has more active assignments than their cap;</li>
 *   <li>{@code OPEN_CASES_MISMATCH}: the analyst's cached open_cases differs from their active assignments.</li>
 * </ul>
 * {@code paymentId} or {@code analystId} is null when the problem is not about one.
 */
public record DeskProblem(String problem, Long paymentId, Long analystId) {

    public static final String MULTIPLE_ACTIVE_ASSIGNMENTS = "MULTIPLE_ACTIVE_ASSIGNMENTS";
    public static final String ASSIGNED_NOT_IN_REVIEW = "ASSIGNED_NOT_IN_REVIEW";
    public static final String ASSIGNED_TO_OFF_DUTY_ANALYST = "ASSIGNED_TO_OFF_DUTY_ANALYST";
    public static final String OVER_CAP = "OVER_CAP";
    public static final String OPEN_CASES_MISMATCH = "OPEN_CASES_MISMATCH";
}
