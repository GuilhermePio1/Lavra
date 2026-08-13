package dev.lavra.episode.messaging;

import dev.lavra.episode.domain.UnknownEpisodeException;
import dev.lavra.shared.messaging.EventHandler;
import dev.lavra.shared.messaging.EventRejectedException;
import java.util.UUID;

/**
 * What the three handlers of this slice have in common: the translation of the
 * slice's own refusals into the language the dispatcher understands.
 *
 * <p>The same shape as {@code EpisodeService.declare} translating an invalid
 * declaration into an HTTP status — the domain says what is wrong, the boundary
 * decides what that costs. Here the cost is a dead letter: a message about an
 * episode this service has no record of will say the same thing on every
 * delivery, so retrying it only delays the moment someone finds out.
 */
abstract class EpisodeEventHandler<T> implements EventHandler<T> {

    @Override
    public final void handle(UUID eventId, T payload) {
        try {
            react(eventId, payload);
        } catch (UnknownEpisodeException unknown) {
            throw new EventRejectedException("UNKNOWN_EPISODE", unknown.getMessage());
        }
    }

    abstract void react(UUID eventId, T payload);

    /**
     * A duration the pipeline cannot use. Zero or negative seconds would round
     * to a debit of zero minutes, which the ledger refuses — better to say so
     * with the reason on the message than to let a check constraint fail four
     * more times on the way to the same dead letter.
     */
    static void requireBillableDuration(UUID episodeId, double durationSeconds) {
        if (!(durationSeconds > 0)) {
            throw new EventRejectedException("INVALID_DURATION",
                    "Episode %s was reported as %s second(s) of audio".formatted(episodeId, durationSeconds));
        }
    }
}
