package dev.lavra.identity;

import dev.lavra.identity.domain.Account;
import dev.lavra.identity.domain.BillingPeriod;
import dev.lavra.identity.domain.Plan;
import dev.lavra.identity.domain.ProcessedMinutes;
import dev.lavra.identity.domain.UsageSnapshot;
import dev.lavra.identity.persistence.PlanRepository;
import dev.lavra.identity.persistence.SubscriptionEntity;
import dev.lavra.identity.persistence.SubscriptionRepository;
import dev.lavra.identity.persistence.UsageLedgerEntity;
import dev.lavra.identity.persistence.UsageLedgerRepository;
import dev.lavra.identity.persistence.UsageQueries;
import dev.lavra.identity.persistence.UserEntity;
import dev.lavra.identity.persistence.UserRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Resolves the authenticated token into the local account, provisioning it on
 * first sight. Entry point of the identity feature: everything that needs to
 * know who is calling — and what they are entitled to — comes through here.
 *
 * <p>Also where minutes are debited, which is the one thing here that happens
 * with no token in hand: the pipeline reports what it processed long after the
 * request that started it is gone. Same subscription, same period roll-over,
 * different trigger.
 */
@Service
public class IdentityService {

    private static final Logger log = LoggerFactory.getLogger(IdentityService.class);

    private final UserRepository userRepository;
    private final SubscriptionRepository subscriptionRepository;
    private final PlanRepository planRepository;
    private final UsageQueries usageQueries;
    private final UsageLedgerRepository usageLedgerRepository;
    private final UserProvisioner userProvisioner;
    private final Clock clock;

    IdentityService(UserRepository userRepository,
                    SubscriptionRepository subscriptionRepository,
                    PlanRepository planRepository,
                    UsageQueries usageQueries,
                    UsageLedgerRepository usageLedgerRepository,
                    UserProvisioner userProvisioner,
                    Clock clock) {
        this.userRepository = userRepository;
        this.subscriptionRepository = subscriptionRepository;
        this.planRepository = planRepository;
        this.usageQueries = usageQueries;
        this.usageLedgerRepository = usageLedgerRepository;
        this.userProvisioner = userProvisioner;
        this.clock = clock;
    }

    /**
     * The account behind {@code jwt}, with plan and consumption for the period
     * that is current right now.
     *
     * <p>Not transactional as a whole: the JIT insert has to be able to fail
     * and be recovered from, which requires its transaction to end before this
     * method reacts to the failure.
     */
    public Account currentAccount(Jwt jwt) {
        TokenIdentity identity = TokenIdentity.from(jwt);
        UserEntity user = findOrProvision(identity);
        SubscriptionEntity subscription = currentSubscription(user.getId());
        Plan plan = planFor(subscription);
        BillingPeriod period = subscription.period();

        return new Account(
                user.getId(),
                user.getEmail(),
                user.getDisplayName(),
                new UsageSnapshot(
                        plan,
                        period,
                        usageQueries.processedMinutesInPeriod(user.getId(), period.start()),
                        usageQueries.countShows(user.getId())));
    }

    private UserEntity findOrProvision(TokenIdentity identity) {
        return userRepository.findByExternalId(identity.externalId())
                .map(existing -> refreshFromToken(existing, identity))
                .orElseGet(() -> provision(identity));
    }

    private UserEntity provision(TokenIdentity identity) {
        try {
            return userProvisioner.provision(identity.externalId(), identity.email(), identity.displayName());
        } catch (DataIntegrityViolationException race) {
            // Two first requests arrived at once and the other one won. The
            // unique constraint on external_id is what makes that safe.
            return userRepository.findByExternalId(identity.externalId())
                    .orElseThrow(() -> new IllegalStateException(
                            "User provisioning failed for " + identity.externalId(), race));
        }
    }

    /** The token is the source of truth for name and e-mail; the local copy follows it. */
    private UserEntity refreshFromToken(UserEntity user, TokenIdentity identity) {
        if (user.refreshProfile(identity.email(), identity.displayName())) {
            return userRepository.save(user);
        }
        return user;
    }

    /**
     * Debits an episode's processed minutes against the owner's current period.
     *
     * <p>At most one debit per episode, ever — checked by episode id across
     * every period, not just this one, so a reprocessing that lands in the
     * following month still does not charge the creator twice (spec 0005). The
     * unique constraint on {@code (episode_id, period_start)} remains the net
     * for two deliveries racing each other.
     *
     * <p>The period is rolled first. A debit arriving after an idle month would
     * otherwise be stamped with a window that has already passed, and land in a
     * period nobody will ever look at again.
     *
     * <p>Nothing here refuses a debit for being over the limit: the work is
     * already done and already paid for by us. The balance goes negative and the
     * next upload is what gets stopped (spec 0004).
     *
     * @param durationSeconds duration of the clean audio; must be positive
     * @throws IllegalArgumentException if the duration cannot be billed
     */
    @Transactional
    public void debitProcessedMinutes(UUID userId, UUID episodeId, double durationSeconds) {
        int minutes = ProcessedMinutes.of(durationSeconds);

        if (usageLedgerRepository.existsByEpisodeId(episodeId)) {
            log.debug("Episode {} was already debited; skipping", episodeId);
            return;
        }

        SubscriptionEntity subscription = currentSubscription(userId);
        usageLedgerRepository.save(new UsageLedgerEntity(
                userId, episodeId, minutes, subscription.period().start(), clock.instant()));

        log.info("Debited {} minute(s) to user {} for episode {}", minutes, userId, episodeId);
    }

    private SubscriptionEntity currentSubscription(UUID userId) {
        SubscriptionEntity subscription = subscriptionRepository.findByUserId(userId)
                .orElseThrow(() -> new IllegalStateException(
                        "User " + userId + " has no subscription"));

        Instant now = clock.instant();
        if (subscription.rollPeriodTo(now)) {
            // The period lapsed while the user was away: consumption resets by
            // moving the window, never by deleting ledger entries.
            return subscriptionRepository.save(subscription);
        }
        return subscription;
    }

    private Plan planFor(SubscriptionEntity subscription) {
        return planRepository.findById(subscription.getPlanCode())
                .orElseThrow(() -> new IllegalStateException(
                        "Unknown plan " + subscription.getPlanCode()))
                .toDomain();
    }
}
