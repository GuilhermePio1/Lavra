package dev.lavra.shared.messaging;

import java.util.UUID;

/**
 * What a feature slice implements to react to an event. One handler per event
 * type; the dispatcher finds them as beans and gives each its own subscription.
 *
 * <p>A handler never sees the broker, never settles a message and never decides
 * whether one should be retried. It does the work and returns, or it throws —
 * and the two kinds of throw mean different things:
 *
 * <ul>
 *   <li>{@link EventRejectedException} — this message will never work. Dead
 *       letter, first delivery, no retry.
 *   <li>anything else — assumed transient. The message goes back on the queue
 *       and the broker dead-letters it once deliveries run out.
 * </ul>
 *
 * <p>Returning normally means "done with this message", which includes the case
 * where the handler decided there was nothing to do. Redelivery is the normal
 * working of an at-least-once broker, so a duplicate is a quiet no-op, never an
 * error (spec 0005).
 *
 * @param <T> the payload type this handler is given, deserialised from the
 *            {@code data} half of the envelope
 */
public interface EventHandler<T> {

    /** Which event this handles; decides the queue and the schema. */
    ConsumedEventType eventType();

    /** The type to deserialise {@code data} into. */
    Class<T> payloadType();

    /**
     * Reacts to one message, already validated against the published schema.
     *
     * @param eventId the envelope's id, for logging and correlation
     * @param payload the {@code data} half of the message
     * @throws EventRejectedException if the message is unprocessable in a way
     *                                no retry would fix
     */
    void handle(UUID eventId, T payload);
}
