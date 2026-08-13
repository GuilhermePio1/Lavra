package dev.lavra.identity.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.hibernate.annotations.Immutable;

/**
 * One debit of processed minutes: a fact, kept forever (spec 0004).
 *
 * <p>Consumption is the sum of these rows for the current period, never a
 * counter someone increments — a counter can be wrong in a way that leaves no
 * trace of how it got there, and a creator disputing their usage deserves an
 * answer per episode.
 *
 * <p>{@code @Immutable} for the same reason as the transition history: rows here
 * are written once. A period that rolls over resets consumption by moving the
 * window, not by touching a single one of them.
 */
@Entity
@Immutable
@Table(name = "usage_ledger")
public class UsageLedgerEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "episode_id", nullable = false)
    private UUID episodeId;

    @Column(nullable = false)
    private int minutes;

    /**
     * Which period this debit counts against — the aggregate keys on it, so a
     * roll-over is what resets consumption.
     */
    @Column(name = "period_start", nullable = false)
    private Instant periodStart;

    @Column(name = "recorded_at", nullable = false)
    private Instant recordedAt;

    protected UsageLedgerEntity() {
        // for JPA
    }

    public UsageLedgerEntity(UUID userId, UUID episodeId, int minutes, Instant periodStart, Instant recordedAt) {
        this.userId = Objects.requireNonNull(userId, "userId");
        this.episodeId = Objects.requireNonNull(episodeId, "episodeId");
        if (minutes <= 0) {
            // The column says the same thing; failing here points at the debit
            // that was wrong instead of at the flush that noticed.
            throw new IllegalArgumentException("minutes must be positive, was " + minutes);
        }
        this.minutes = minutes;
        this.periodStart = Objects.requireNonNull(periodStart, "periodStart");
        this.recordedAt = Objects.requireNonNull(recordedAt, "recordedAt");
    }

    public UUID getUserId() {
        return userId;
    }

    public UUID getEpisodeId() {
        return episodeId;
    }

    public int getMinutes() {
        return minutes;
    }

    public Instant getPeriodStart() {
        return periodStart;
    }
}
