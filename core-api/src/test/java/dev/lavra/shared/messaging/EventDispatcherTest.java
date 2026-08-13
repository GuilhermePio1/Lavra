package dev.lavra.shared.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.lavra.shared.messaging.Settlement.Disposition;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The settlement table of spec 0005, one row at a time.
 *
 * <p>No broker, no database, no Spring: the dispatcher was pulled out of the
 * adapter precisely so that "what happens to this message" is a question a plain
 * unit test can ask (ADR-0017). The messages below are real ones — they go
 * through the same schema validation the service applies in production.
 */
class EventDispatcherTest {

    private final RecordingHandler handler = new RecordingHandler();
    private final EventDispatcher dispatcher =
            new EventDispatcher(List.of(handler), EventMapper.create());

    private static final UUID EPISODE = UUID.fromString("6f1d2c3a-0000-0000-0000-000000000000");

    @Test
    @DisplayName("a valid message is handled and completed")
    void completesValidMessage() {
        Settlement settlement = dispatcher.dispatch(
                ConsumedEventType.MEDIA_TRANSCRIBING_V1, transcribing(EPISODE, 1830));

        assertThat(settlement.disposition()).isEqualTo(Disposition.COMPLETE);
        assertThat(handler.handled.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("a handler that decides there is nothing to do still completes")
    void completesWhenHandlerDoesNothing() {
        handler.behaviour = payload -> {
            // A duplicate: the handler looks, shrugs, returns.
        };

        assertThat(dispatcher.dispatch(ConsumedEventType.MEDIA_TRANSCRIBING_V1, transcribing(EPISODE, 60))
                .disposition()).isEqualTo(Disposition.COMPLETE);
    }

    @Test
    @DisplayName("a body that is not JSON is dead-lettered on the first delivery")
    void deadLettersMalformedJson() {
        Settlement settlement = dispatcher.dispatch(ConsumedEventType.MEDIA_TRANSCRIBING_V1, "{ this is not json");

        assertThat(settlement.disposition()).isEqualTo(Disposition.DEAD_LETTER);
        assertThat(settlement.reason()).isEqualTo("MALFORMED_JSON");
        assertThat(handler.handled.get()).isZero();
    }

    @Test
    @DisplayName("a payload that violates the published schema is dead-lettered")
    void deadLettersSchemaViolation() {
        // durationSeconds is required by media.transcribing.v1.json.
        String json = """
                {
                  "eventId": "3f2504e0-4f89-11d3-9a0c-0305e82c3301",
                  "eventType": "media.transcribing.v1",
                  "occurredAt": "2026-08-11T10:00:00Z",
                  "data": { "episodeId": "%s" }
                }
                """.formatted(EPISODE);

        Settlement settlement = dispatcher.dispatch(ConsumedEventType.MEDIA_TRANSCRIBING_V1, json);

        assertThat(settlement.disposition()).isEqualTo(Disposition.DEAD_LETTER);
        assertThat(settlement.reason()).isEqualTo("SCHEMA_VIOLATION");
        assertThat(handler.handled.get()).isZero();
    }

    @Test
    @DisplayName("an unknown field is a schema violation too, not something to ignore")
    void deadLettersUnknownField() {
        String json = """
                {
                  "eventId": "3f2504e0-4f89-11d3-9a0c-0305e82c3301",
                  "eventType": "media.transcribing.v1",
                  "occurredAt": "2026-08-11T10:00:00Z",
                  "data": { "episodeId": "%s", "durationSeconds": 60, "mood": "confident" }
                }
                """.formatted(EPISODE);

        assertThat(dispatcher.dispatch(ConsumedEventType.MEDIA_TRANSCRIBING_V1, json).reason())
                .isEqualTo("SCHEMA_VIOLATION");
    }

    @Test
    @DisplayName("a message announcing another event type is on the wrong queue")
    void deadLettersEventTypeMismatch() {
        String json = """
                {
                  "eventId": "3f2504e0-4f89-11d3-9a0c-0305e82c3301",
                  "eventType": "media.processed.v1",
                  "occurredAt": "2026-08-11T10:00:00Z",
                  "data": { "episodeId": "%s", "durationSeconds": 60 }
                }
                """.formatted(EPISODE);

        Settlement settlement = dispatcher.dispatch(ConsumedEventType.MEDIA_TRANSCRIBING_V1, json);

        assertThat(settlement.disposition()).isEqualTo(Disposition.DEAD_LETTER);
        assertThat(settlement.reason()).isEqualTo("EVENT_TYPE_MISMATCH");
    }

    @Test
    @DisplayName("what the handler rejects is dead-lettered with the handler's reason")
    void deadLettersWhatTheHandlerRejects() {
        handler.behaviour = payload -> {
            throw new EventRejectedException("UNKNOWN_EPISODE", "Episode " + payload.episodeId() + " does not exist");
        };

        Settlement settlement = dispatcher.dispatch(
                ConsumedEventType.MEDIA_TRANSCRIBING_V1, transcribing(EPISODE, 60));

        assertThat(settlement.disposition()).isEqualTo(Disposition.DEAD_LETTER);
        assertThat(settlement.reason()).isEqualTo("UNKNOWN_EPISODE");
        assertThat(settlement.description()).contains(EPISODE.toString());
    }

    @Test
    @DisplayName("any other failure is assumed transient and the message is abandoned")
    void abandonsOnUnclassifiedFailure() {
        handler.behaviour = payload -> {
            throw new IllegalStateException("the database went away");
        };

        Settlement settlement = dispatcher.dispatch(
                ConsumedEventType.MEDIA_TRANSCRIBING_V1, transcribing(EPISODE, 60));

        assertThat(settlement.disposition()).isEqualTo(Disposition.ABANDON);
        assertThat(settlement.isDeadLetter()).isFalse();
    }

    @Test
    @DisplayName("two handlers for one event type is a wiring error, caught at startup")
    void refusesTwoHandlersForOneType() {
        assertThatThrownBy(() -> new EventDispatcher(
                List.of(new RecordingHandler(), new RecordingHandler()), EventMapper.create()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("media.transcribing.v1");
    }

    private static String transcribing(UUID episodeId, double durationSeconds) {
        return """
                {
                  "eventId": "3f2504e0-4f89-11d3-9a0c-0305e82c3301",
                  "eventType": "media.transcribing.v1",
                  "occurredAt": "2026-08-11T10:00:00Z",
                  "data": { "episodeId": "%s", "durationSeconds": %s }
                }
                """.formatted(episodeId, durationSeconds);
    }

    /** A handler whose reaction each test decides. */
    private static final class RecordingHandler implements EventHandler<TestPayload> {

        private final AtomicInteger handled = new AtomicInteger();
        private java.util.function.Consumer<TestPayload> behaviour = payload -> {
        };

        @Override
        public ConsumedEventType eventType() {
            return ConsumedEventType.MEDIA_TRANSCRIBING_V1;
        }

        @Override
        public Class<TestPayload> payloadType() {
            return TestPayload.class;
        }

        @Override
        public void handle(UUID eventId, TestPayload payload) {
            handled.incrementAndGet();
            behaviour.accept(payload);
        }
    }

    private record TestPayload(UUID episodeId, double durationSeconds) {
    }
}
