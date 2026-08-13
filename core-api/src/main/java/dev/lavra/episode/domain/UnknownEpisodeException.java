package dev.lavra.episode.domain;

import java.util.UUID;

/**
 * An episode the pipeline was told about and this service has no record of.
 *
 * <p>Only reachable from the consuming side. A request cannot produce it — there
 * an unknown id and someone else's episode are deliberately the same 404 — but a
 * message can, and the two deserve different answers: a 404 is a fact about
 * authorisation, this is a fact about a message that will never work.
 */
public class UnknownEpisodeException extends RuntimeException {

    private final UUID episodeId;

    public UnknownEpisodeException(UUID episodeId) {
        super("Episode " + episodeId + " does not exist");
        this.episodeId = episodeId;
    }

    public UUID episodeId() {
        return episodeId;
    }
}
