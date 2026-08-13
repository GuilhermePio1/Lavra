package dev.lavra.identity.persistence;

import java.util.UUID;
import org.springframework.data.repository.Repository;

/**
 * Writes and existence checks on the ledger. Reading it back as objects is not
 * something anything needs: consumption is an aggregate, and
 * {@link UsageQueries} sums it in SQL (ADR-0014).
 */
public interface UsageLedgerRepository extends Repository<UsageLedgerEntity, Long> {

    /**
     * Whether this episode was ever debited — in any period, which is stronger
     * than the {@code (episode_id, period_start)} unique constraint and is the
     * rule spec 0005 states: an episode is paid for at most once in its life, so
     * reprocessing across a period boundary still does not charge the creator
     * twice. The constraint stays as the net for two simultaneous deliveries.
     */
    boolean existsByEpisodeId(UUID episodeId);

    UsageLedgerEntity save(UsageLedgerEntity entry);
}
