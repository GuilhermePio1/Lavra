package dev.lavra.identity.domain;

/**
 * How audio duration becomes billable minutes.
 *
 * <p>Its own type, and in the domain, because it is a pricing rule and not a
 * unit conversion: rounding up is what makes a thirty-second episode cost a
 * minute instead of nothing, and where the rounding happens decides who absorbs
 * the seconds. Plain Java, so the rule is testable without a database (ADR-0013).
 */
public final class ProcessedMinutes {

    private ProcessedMinutes() {
    }

    /**
     * Billable minutes for a piece of audio, always rounded up.
     *
     * @param durationSeconds duration of the clean audio, as the worker measured
     *                        it; must be positive, since a debit of zero minutes
     *                        is not a debit and the ledger refuses one
     * @throws IllegalArgumentException if the duration is not a positive, finite
     *                                  number
     */
    public static int of(double durationSeconds) {
        if (!Double.isFinite(durationSeconds) || durationSeconds <= 0) {
            throw new IllegalArgumentException("durationSeconds must be positive, was " + durationSeconds);
        }
        return (int) Math.ceil(durationSeconds / 60.0);
    }
}
