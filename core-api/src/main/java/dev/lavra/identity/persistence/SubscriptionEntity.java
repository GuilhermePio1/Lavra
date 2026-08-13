package dev.lavra.identity.persistence;

import dev.lavra.identity.domain.BillingPeriod;
import dev.lavra.identity.domain.PlanCode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

@Entity
@Table(name = "subscriptions")
@EntityListeners(AuditingEntityListener.class)
public class SubscriptionEntity {

    @Id
    private UUID id;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Enumerated(EnumType.STRING)
    @Column(name = "plan_code", nullable = false)
    private PlanCode planCode;

    @Column(name = "period_start", nullable = false)
    private Instant periodStart;

    @Column(name = "period_end", nullable = false)
    private Instant periodEnd;

    @CreatedDate
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @LastModifiedDate
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected SubscriptionEntity() {
        // for JPA
    }

    public SubscriptionEntity(UUID userId, PlanCode planCode, BillingPeriod period) {
        this.id = UUID.randomUUID();
        this.userId = userId;
        this.planCode = planCode;
        this.periodStart = period.start();
        this.periodEnd = period.end();
    }

    public BillingPeriod period() {
        return new BillingPeriod(periodStart, periodEnd);
    }

    /**
     * Advances the stored period until it contains {@code now}. Returns whether
     * the period actually moved, so the caller can skip a pointless write.
     */
    public boolean rollPeriodTo(Instant now) {
        BillingPeriod rolled = period().rolledTo(now);
        if (rolled.equals(period())) {
            return false;
        }
        this.periodStart = rolled.start();
        this.periodEnd = rolled.end();
        return true;
    }

    public UUID getId() {
        return id;
    }

    public UUID getUserId() {
        return userId;
    }

    public PlanCode getPlanCode() {
        return planCode;
    }
}
