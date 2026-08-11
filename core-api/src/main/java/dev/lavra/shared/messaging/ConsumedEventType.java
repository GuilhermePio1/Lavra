package dev.lavra.shared.messaging;

import java.util.Optional;
import java.util.stream.Stream;

/**
 * The events this service consumes, each bound to the queue that carries it —
 * the mirror of {@link EventType}, which lists what it publishes.
 *
 * <p>Two enums rather than one so that the compiler enforces the direction: an
 * event that only ever arrives cannot be handed to {@code publish}, and one that
 * only ever leaves cannot be subscribed to. The same versioning rule applies to
 * both — {@code wireName} is the {@code eventType} constant of the message and
 * the name of the schema file in {@code contracts/events/}, and a breaking
 * change adds an entry for {@code vN+1} instead of editing one.
 */
public enum ConsumedEventType {

    /** Audio cleanup finished; transcription is starting (progress, spec 0005). */
    MEDIA_TRANSCRIBING_V1("media.transcribing.v1", "media-transcribing"),

    /** Clean audio and transcript are in the blob; content generation may start. */
    MEDIA_PROCESSED_V1("media.processed.v1", "media-processed"),

    /** The worker gave up on this episode. */
    PROCESSING_FAILED_V1("processing.failed.v1", "processing-failed");

    private final String wireName;
    private final String queue;

    ConsumedEventType(String wireName, String queue) {
        this.wireName = wireName;
        this.queue = queue;
    }

    /**
     * The type carrying this {@code eventType} constant, or empty for one this
     * service has no contract for — which the dispatcher treats as poison, not
     * as something to retry.
     */
    public static Optional<ConsumedEventType> ofWireName(String wireName) {
        return Stream.of(values())
                .filter(type -> type.wireName.equals(wireName))
                .findFirst();
    }

    public String wireName() {
        return wireName;
    }

    public String queue() {
        return queue;
    }
}
