package dev.lavra.episode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import dev.lavra.shared.blob.RecordingBlobStorage;
import dev.lavra.shared.messaging.ConsumedEventType;
import dev.lavra.shared.messaging.EventDispatcher;
import dev.lavra.shared.messaging.RecordingEventPublisher;
import dev.lavra.shared.messaging.Settlement;
import dev.lavra.shared.messaging.Settlement.Disposition;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The consuming half of the pipeline (spec 0005), against a real Postgres with
 * the real migrations.
 *
 * <p>Messages go in through the {@link EventDispatcher}, which is where the
 * schema validation lives — so every payload here is checked against
 * {@code contracts/events/} on the way in, exactly as a message from the worker
 * would be, and the verdict each one gets is the verdict the broker would be
 * given. What is left out is the broker itself: no queue, no lock, no
 * redelivery. That is {@code ServiceBusEventConsumerEmulatorIT}'s job.
 *
 * <p>Episodes are set up through the API rather than with inserts: an episode
 * that reached {@code AUDIO_PROCESSING} the way a real one does brings its
 * owner, subscription and blob paths with it.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(properties = {
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=http://localhost:8081/lavra",
        // The dispatcher is called directly; nothing subscribes to a queue.
        "lavra.messaging.consumer.enabled=false"
})
class EpisodePipelineIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    @TestConfiguration(proxyBeanMethods = false)
    static class Doubles {

        @Bean
        @Primary
        RecordingBlobStorage recordingBlobStorage(Clock clock) {
            return new RecordingBlobStorage(clock);
        }

        @Bean
        @Primary
        RecordingEventPublisher recordingEventPublisher(Clock clock) {
            return new RecordingEventPublisher(clock);
        }
    }

    private static final long MP3_SIZE = 42_000_000L;

    /** 30.5 minutes: the duration whose debit is 31 and not 30 (spec 0005). */
    private static final double LONG_EPISODE_SECONDS = 1830;

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcClient jdbcClient;

    @Autowired
    RecordingBlobStorage blobStorage;

    @Autowired
    EventDispatcher dispatcher;

    @Test
    @DisplayName("progress then completion: TRANSCRIBING first, then GENERATING in one move")
    void movesThroughTranscribingWhenProgressArrives() throws Exception {
        RequestPostProcessor token = someone();
        String episodeId = processingEpisode(token);

        assertThat(dispatch(ConsumedEventType.MEDIA_TRANSCRIBING_V1, transcribing(episodeId, 600)).disposition())
                .isEqualTo(Disposition.COMPLETE);
        assertThat(statusOf(episodeId)).isEqualTo("TRANSCRIBING");
        assertThat(durationOf(episodeId)).isEqualTo(600);

        assertThat(dispatch(ConsumedEventType.MEDIA_PROCESSED_V1, processed(episodeId, 600)).disposition())
                .isEqualTo(Disposition.COMPLETE);
        assertThat(statusOf(episodeId)).isEqualTo("GENERATING");

        assertThat(transitionsOf(episodeId))
                .containsExactly(
                        "PENDING_UPLOAD->RECEIVED",
                        "RECEIVED->AUDIO_PROCESSING",
                        "AUDIO_PROCESSING->TRANSCRIBING",
                        "TRANSCRIBING->GENERATING");
    }

    @Test
    @DisplayName("progress lost: the completion event still finishes the pipeline, recording both moves")
    void completesWithoutTheProgressEvent() throws Exception {
        RequestPostProcessor token = someone();
        String episodeId = processingEpisode(token);

        dispatch(ConsumedEventType.MEDIA_PROCESSED_V1, processed(episodeId, LONG_EPISODE_SECONDS));

        assertThat(statusOf(episodeId)).isEqualTo("GENERATING");
        assertThat(transitionsOf(episodeId))
                .endsWith("AUDIO_PROCESSING->TRANSCRIBING", "TRANSCRIBING->GENERATING");
    }

    @Test
    @DisplayName("out of order: progress arriving after completion changes nothing and is not dead-lettered")
    void ignoresLateProgressEvent() throws Exception {
        RequestPostProcessor token = someone();
        String episodeId = processingEpisode(token);

        dispatch(ConsumedEventType.MEDIA_PROCESSED_V1, processed(episodeId, 600));
        Settlement late = dispatch(ConsumedEventType.MEDIA_TRANSCRIBING_V1, transcribing(episodeId, 600));

        assertThat(late.disposition()).isEqualTo(Disposition.COMPLETE);
        assertThat(statusOf(episodeId)).isEqualTo("GENERATING");
        assertThat(transitionsOf(episodeId)).hasSize(4);
    }

    @Test
    @DisplayName("completion stores the worker's output: clean audio, transcript and duration")
    void storesWhatTheWorkerProduced() throws Exception {
        RequestPostProcessor token = someone();
        String episodeId = processingEpisode(token);

        dispatch(ConsumedEventType.MEDIA_PROCESSED_V1, processed(episodeId, LONG_EPISODE_SECONDS));

        Map<String, Object> row = jdbcClient
                .sql("select processed_blob_path, transcript_blob_path, duration_seconds from episodes where id = :id")
                .param("id", UUID.fromString(episodeId))
                .query()
                .singleRow();
        assertThat(row.get("processed_blob_path")).isEqualTo("processed/" + episodeId + "/clean.mp3");
        assertThat(row.get("transcript_blob_path")).isEqualTo("processed/" + episodeId + "/transcript.json");
        assertThat(row.get("duration_seconds")).isEqualTo(1830);
    }

    @Test
    @DisplayName("30.5 minutes of audio debits 31 minutes to the owner, in the current period")
    void debitsRoundedUpMinutesToTheOwner() throws Exception {
        RequestPostProcessor token = someone();
        String episodeId = processingEpisode(token);

        dispatch(ConsumedEventType.MEDIA_PROCESSED_V1, processed(episodeId, LONG_EPISODE_SECONDS));

        Map<String, Object> debit = jdbcClient
                .sql("""
                        select l.minutes, l.user_id, l.period_start, s.period_start as subscription_period
                        from usage_ledger l
                        join subscriptions s on s.user_id = l.user_id
                        where l.episode_id = :id
                        """)
                .param("id", UUID.fromString(episodeId))
                .query()
                .singleRow();
        assertThat(debit.get("minutes")).isEqualTo(31);
        assertThat(debit.get("period_start")).isEqualTo(debit.get("subscription_period"));
        assertThat(debit.get("user_id")).isEqualTo(ownerOf(episodeId));
    }

    @Test
    @DisplayName("the debit shows up in GET /me straight away")
    void debitIsVisibleOnMe() throws Exception {
        RequestPostProcessor token = someone();
        String episodeId = processingEpisode(token);

        dispatch(ConsumedEventType.MEDIA_PROCESSED_V1, processed(episodeId, LONG_EPISODE_SECONDS));

        mockMvc.perform(get("/api/v1/me").with(token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.usage.processedMinutesUsed").value(31));
    }

    @Test
    @DisplayName("the same completion delivered twice debits once and moves the episode once")
    void isIdempotentOnRedelivery() throws Exception {
        RequestPostProcessor token = someone();
        String episodeId = processingEpisode(token);

        dispatch(ConsumedEventType.MEDIA_PROCESSED_V1, processed(episodeId, LONG_EPISODE_SECONDS));
        Settlement redelivery = dispatch(ConsumedEventType.MEDIA_PROCESSED_V1, processed(episodeId, LONG_EPISODE_SECONDS));

        assertThat(redelivery.disposition()).isEqualTo(Disposition.COMPLETE);
        assertThat(ledgerRowsFor(episodeId)).isEqualTo(1);
        assertThat(transitionsOf(episodeId)).hasSize(4);
    }

    @Test
    @DisplayName("a debit over the plan's limit completes the episode and blocks the next upload")
    void allowsTheOverdraftAndStopsTheNextUpload() throws Exception {
        RequestPostProcessor token = someone();
        String showId = createShow(token);
        String episodeId = processingEpisode(token, showId);

        // FREE allows 90 minutes a month; this episode alone is 95.
        dispatch(ConsumedEventType.MEDIA_PROCESSED_V1, processed(episodeId, 95 * 60));

        assertThat(statusOf(episodeId)).isEqualTo("GENERATING");
        mockMvc.perform(post("/api/v1/episodes").with(token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"showId": "%s", "filename": "outro.mp3", "contentType": "audio/mpeg",
                                 "sizeBytes": %d}
                                """.formatted(showId, MP3_SIZE)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PLAN_QUOTA_EXCEEDED"));
    }

    @Test
    @DisplayName("reprocessing does not debit again, not even in the following period")
    void neverDebitsAnEpisodeTwice() throws Exception {
        RequestPostProcessor token = someone();
        String episodeId = processingEpisode(token);
        dispatch(ConsumedEventType.MEDIA_PROCESSED_V1, processed(episodeId, LONG_EPISODE_SECONDS));

        // The episode failed later and was reprocessed a month on: put it back
        // where a republished episode.uploaded would, and move the subscription
        // window as a roll-over would.
        jdbcClient.sql("update episodes set status = 'AUDIO_PROCESSING' where id = :id")
                .param("id", UUID.fromString(episodeId)).update();
        jdbcClient.sql("""
                        update subscriptions
                        set period_start = period_start + interval '1 month',
                            period_end   = period_end   + interval '1 month'
                        where user_id = :userId
                        """)
                .param("userId", ownerOf(episodeId)).update();

        dispatch(ConsumedEventType.MEDIA_PROCESSED_V1, processed(episodeId, LONG_EPISODE_SECONDS));

        // Not merely one per period — one, full stop. The unique constraint on
        // (episode_id, period_start) would have allowed a second row here.
        assertThat(ledgerRowsFor(episodeId)).isEqualTo(1);
    }

    @Test
    @DisplayName("a failure report fails the episode and is visible with its stage and code")
    void recordsTheWorkersFailure() throws Exception {
        RequestPostProcessor token = someone();
        String episodeId = processingEpisode(token);

        Settlement settlement = dispatch(ConsumedEventType.PROCESSING_FAILED_V1, failed(episodeId, "TRANSCRIBING"));

        assertThat(settlement.disposition()).isEqualTo(Disposition.COMPLETE);
        mockMvc.perform(get("/api/v1/episodes/" + episodeId).with(token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                // The stage is the worker's: this episode never left
                // AUDIO_PROCESSING, because no progress event arrived.
                .andExpect(jsonPath("$.failure.stage").value("TRANSCRIBING"))
                .andExpect(jsonPath("$.failure.errorCode").value("TRANSCRIPTION_API_ERROR"))
                .andExpect(jsonPath("$.failure.errorMessage").value("Whisper returned 503"));
    }

    @Test
    @DisplayName("a failure report for an episode that already failed is dropped, not dead-lettered")
    void dropsRedundantFailureReport() throws Exception {
        RequestPostProcessor token = someone();
        String episodeId = processingEpisode(token);
        dispatch(ConsumedEventType.PROCESSING_FAILED_V1, failed(episodeId, "AUDIO_PROCESSING"));

        Settlement second = dispatch(ConsumedEventType.PROCESSING_FAILED_V1, failed(episodeId, "AUDIO_PROCESSING"));

        assertThat(second.disposition()).isEqualTo(Disposition.COMPLETE);
        assertThat(transitionsOf(episodeId)).hasSize(3);
    }

    @Test
    @DisplayName("an episode nobody ever created is dead-lettered, and the queue keeps moving")
    void deadLettersUnknownEpisode() throws Exception {
        RequestPostProcessor token = someone();
        String stranger = UUID.randomUUID().toString();

        Settlement settlement = dispatch(ConsumedEventType.MEDIA_PROCESSED_V1, processed(stranger, 600));

        assertThat(settlement.disposition()).isEqualTo(Disposition.DEAD_LETTER);
        assertThat(settlement.reason()).isEqualTo("UNKNOWN_EPISODE");

        // The next message is unaffected — nothing is stuck.
        String episodeId = processingEpisode(token);
        assertThat(dispatch(ConsumedEventType.MEDIA_PROCESSED_V1, processed(episodeId, 600)).disposition())
                .isEqualTo(Disposition.COMPLETE);
    }

    @Test
    @DisplayName("a duration that cannot be billed is dead-lettered with a reason, not by a constraint")
    void deadLettersUnbillableDuration() throws Exception {
        RequestPostProcessor token = someone();
        String episodeId = processingEpisode(token);

        Settlement settlement = dispatch(ConsumedEventType.MEDIA_PROCESSED_V1, processed(episodeId, 0));

        assertThat(settlement.reason()).isEqualTo("INVALID_DURATION");
        assertThat(statusOf(episodeId)).isEqualTo("AUDIO_PROCESSING");
        assertThat(ledgerRowsFor(episodeId)).isZero();
    }

    // --- messages ----------------------------------------------------------

    private static String transcribing(String episodeId, double durationSeconds) {
        return """
                {
                  "eventId": "%s",
                  "eventType": "media.transcribing.v1",
                  "occurredAt": "2026-08-11T10:00:00Z",
                  "data": { "episodeId": "%s", "durationSeconds": %s }
                }
                """.formatted(UUID.randomUUID(), episodeId, durationSeconds);
    }

    private static String processed(String episodeId, double durationSeconds) {
        return """
                {
                  "eventId": "%s",
                  "eventType": "media.processed.v1",
                  "occurredAt": "2026-08-11T10:20:00Z",
                  "data": {
                    "episodeId": "%s",
                    "cleanAudioBlobPath": "processed/%s/clean.mp3",
                    "transcriptBlobPath": "processed/%s/transcript.json",
                    "durationSeconds": %s,
                    "metrics": {
                      "inputLoudnessLufs": -23.4,
                      "outputLoudnessLufs": -16.0,
                      "silenceRemovedSeconds": 74.5,
                      "noiseReductionApplied": true
                    },
                    "transcriptionProvider": "azure-openai-whisper"
                  }
                }
                """.formatted(UUID.randomUUID(), episodeId, episodeId, episodeId, durationSeconds);
    }

    private static String failed(String episodeId, String stage) {
        return """
                {
                  "eventId": "%s",
                  "eventType": "processing.failed.v1",
                  "occurredAt": "2026-08-11T10:05:00Z",
                  "data": {
                    "episodeId": "%s",
                    "stage": "%s",
                    "errorCode": "TRANSCRIPTION_API_ERROR",
                    "errorMessage": "Whisper returned 503",
                    "retryable": true
                  }
                }
                """.formatted(UUID.randomUUID(), episodeId, stage);
    }

    private Settlement dispatch(ConsumedEventType type, String message) {
        return dispatcher.dispatch(type, message);
    }

    // --- fixtures and assertions -------------------------------------------

    /** A fresh identity per test, so no test inherits another's episodes or quota. */
    private static RequestPostProcessor someone() {
        String oid = "pipeline-user-" + UUID.randomUUID();
        return jwt().jwt(builder -> builder
                .claim("oid", oid)
                .claim("preferred_username", oid + "@lavra.dev")
                .claim("name", "Pipeline User"));
    }

    private String createShow(RequestPostProcessor token) throws Exception {
        String body = mockMvc.perform(post("/api/v1/shows").with(token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "Expulsando Demônios"}
                                """))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }

    private String processingEpisode(RequestPostProcessor token) throws Exception {
        return processingEpisode(token, createShow(token));
    }

    /** An episode that got as far as the worker: uploaded, confirmed, handed over. */
    private String processingEpisode(RequestPostProcessor token, String showId) throws Exception {
        String ticket = mockMvc.perform(post("/api/v1/episodes").with(token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"showId": "%s", "filename": "episodio.mp3", "contentType": "audio/mpeg",
                                 "sizeBytes": %d, "title": "Husserl e o demônio"}
                                """.formatted(showId, MP3_SIZE)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        blobStorage.store(JsonPath.read(ticket, "$.upload.blobPath"), MP3_SIZE, "audio/mpeg");
        String episodeId = JsonPath.read(ticket, "$.episode.id");

        mockMvc.perform(post("/api/v1/episodes/" + episodeId + "/upload-complete").with(token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AUDIO_PROCESSING"));
        return episodeId;
    }

    private String statusOf(String episodeId) {
        return jdbcClient.sql("select status from episodes where id = :id")
                .param("id", UUID.fromString(episodeId))
                .query(String.class)
                .single();
    }

    private Integer durationOf(String episodeId) {
        return jdbcClient.sql("select duration_seconds from episodes where id = :id")
                .param("id", UUID.fromString(episodeId))
                .query(Integer.class)
                .single();
    }

    private UUID ownerOf(String episodeId) {
        return jdbcClient.sql("""
                        select s.user_id from episodes e
                        join shows s on s.id = e.show_id
                        where e.id = :id
                        """)
                .param("id", UUID.fromString(episodeId))
                .query(UUID.class)
                .single();
    }

    private int ledgerRowsFor(String episodeId) {
        return jdbcClient.sql("select count(*) from usage_ledger where episode_id = :id")
                .param("id", UUID.fromString(episodeId))
                .query(Integer.class)
                .single();
    }

    /** The episode's history as {@code FROM->TO}, oldest first. */
    private List<String> transitionsOf(String episodeId) {
        return jdbcClient.sql("""
                        select from_status || '->' || to_status
                        from episode_state_transitions
                        where episode_id = :id
                        order by occurred_at, id
                        """)
                .param("id", UUID.fromString(episodeId))
                .query(String.class)
                .list();
    }
}
