package dev.lavra.shared.messaging;

import com.networknt.schema.Error;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Turns a message into a verdict: validate the envelope, hand the payload to
 * the handler that asked for it, and say what should happen to the message.
 *
 * <p>No Azure type appears here, on purpose (ADR-0017). Every row of the
 * settlement table in spec 0005 is reachable from a plain string, so the rules
 * that decide whether a message is retried or dead-lettered are tested in
 * milliseconds and without Docker.
 *
 * <p>The order of the checks is the contract: a message is parsed, then
 * recognised, then validated against its published schema, and only then does a
 * handler see it. Nothing downstream has to re-check what the schema already
 * guarantees.
 */
public class EventDispatcher {

    private static final Logger log = LoggerFactory.getLogger(EventDispatcher.class);

    private final Map<ConsumedEventType, EventHandler<?>> handlers = new EnumMap<>(ConsumedEventType.class);
    private final ObjectMapper mapper;

    public EventDispatcher(List<EventHandler<?>> handlers, ObjectMapper mapper) {
        this.mapper = mapper;
        for (EventHandler<?> handler : handlers) {
            EventHandler<?> previous = this.handlers.put(handler.eventType(), handler);
            if (previous != null) {
                // Two handlers on one queue would each see half the messages,
                // and which half would depend on bean ordering.
                throw new IllegalStateException(
                        "Two handlers for " + handler.eventType().wireName() + ": "
                                + previous.getClass().getName() + " and " + handler.getClass().getName());
            }
            // A schema missing from the classpath is a packaging mistake, and
            // one that would otherwise surface as every message of that type
            // failing in a way that looks transient. Better at startup.
            EventSchemas.requirePublished(handler.eventType().wireName());
        }
    }

    /** The event types someone is listening for — one subscription each. */
    public java.util.Set<ConsumedEventType> subscribedTypes() {
        return java.util.Set.copyOf(handlers.keySet());
    }

    /**
     * Decides the fate of one message that arrived on the queue of
     * {@code expected}.
     *
     * @param expected the type the queue carries; a message announcing anything
     *                 else is on the wrong queue and is treated as poison
     * @param body     the raw message body
     */
    public Settlement dispatch(ConsumedEventType expected, String body) {
        JsonNode envelope;
        try {
            envelope = mapper.readTree(body);
        } catch (JacksonException malformed) {
            return rejected(expected, "MALFORMED_JSON", "Body is not valid JSON: " + malformed.getOriginalMessage());
        }

        String announced = envelope.path("eventType").asString(null);
        if (!expected.wireName().equals(announced)) {
            return rejected(expected, "EVENT_TYPE_MISMATCH",
                    "Queue '%s' carries %s; message announced '%s'"
                            .formatted(expected.queue(), expected.wireName(), announced));
        }

        List<Error> violations = EventSchemas.validate(expected.wireName(), body);
        if (!violations.isEmpty()) {
            return rejected(expected, "SCHEMA_VIOLATION",
                    "Message does not satisfy %s.json: %s".formatted(expected.wireName(), violations));
        }

        UUID eventId;
        Object payload;
        try {
            // Past the schema, so the fields are there and are the right shape.
            // What can still fail is this service's own reading of them — a
            // record component the payload type declares and the schema does
            // not, for instance — and that is a bug here, not a broker problem.
            eventId = UUID.fromString(envelope.path("eventId").asString());
            payload = mapper.treeToValue(envelope.path("data"), handler(expected).payloadType());
        } catch (RuntimeException unreadable) {
            return rejected(expected, "UNREADABLE_PAYLOAD",
                    "Valid against the schema but unreadable as %s: %s"
                            .formatted(handler(expected).payloadType().getSimpleName(), unreadable.getMessage()));
        }

        try {
            handle(expected, eventId, payload);
        } catch (EventRejectedException poison) {
            return rejected(expected, poison.reason(), poison.getMessage());
        } catch (RuntimeException transientFailure) {
            // Everything unclassified is assumed retryable — including a bug of
            // ours. The broker gives it four more chances and then dead-letters
            // it, which is slower than deciding here but never throws away a
            // message that a restart would have processed.
            log.warn("Returning {} eventId={} to queue '{}' after a failure: {}",
                    expected.wireName(), eventId, expected.queue(), transientFailure.toString());
            return Settlement.abandon();
        }

        return Settlement.complete();
    }

    @SuppressWarnings("unchecked")
    private void handle(ConsumedEventType type, UUID eventId, Object payload) {
        ((EventHandler<Object>) handler(type)).handle(eventId, payload);
    }

    private EventHandler<?> handler(ConsumedEventType type) {
        EventHandler<?> handler = handlers.get(type);
        if (handler == null) {
            throw new IllegalStateException("No handler for " + type.wireName());
        }
        return handler;
    }

    /**
     * The one place a dead letter is logged, at {@code ERROR}: reaching the DLQ
     * means a human has to look, and that promise is only worth something if
     * every path there says so out loud (spec 0005).
     */
    private Settlement rejected(ConsumedEventType type, String reason, String description) {
        log.error("Dead-lettering a message from queue '{}': {} — {}", type.queue(), reason, description);
        return Settlement.deadLetter(reason, description);
    }
}
