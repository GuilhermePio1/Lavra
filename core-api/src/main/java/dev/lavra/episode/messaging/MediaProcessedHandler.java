package dev.lavra.episode.messaging;

import dev.lavra.episode.EpisodePipelineService;
import dev.lavra.shared.messaging.ConsumedEventType;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The worker's completion report: clean audio and transcript are in the blob
 * (spec 0005).
 */
@Component
class MediaProcessedHandler extends EpisodeEventHandler<MediaProcessedPayload> {

    private static final Logger log = LoggerFactory.getLogger(MediaProcessedHandler.class);

    private final EpisodePipelineService pipeline;

    MediaProcessedHandler(EpisodePipelineService pipeline) {
        this.pipeline = pipeline;
    }

    @Override
    public ConsumedEventType eventType() {
        return ConsumedEventType.MEDIA_PROCESSED_V1;
    }

    @Override
    public Class<MediaProcessedPayload> payloadType() {
        return MediaProcessedPayload.class;
    }

    @Override
    void react(UUID eventId, MediaProcessedPayload payload) {
        requireBillableDuration(payload.episodeId(), payload.durationSeconds());

        pipeline.mediaProcessed(
                payload.episodeId(),
                payload.cleanAudioBlobPath(),
                payload.transcriptBlobPath(),
                payload.durationSeconds());

        // The only home the cleanup metrics have until a column and a screen
        // exist for them (spec 0005). Written for every delivery, duplicates
        // included: the eventId is on the line, so two of these are readable as
        // one message twice rather than as audio processed twice.
        log.info("Episode {} processed in {}s by {}: loudness {} -> {} LUFS, {}s of silence removed, eventId={}",
                payload.episodeId(),
                payload.durationSeconds(),
                payload.transcriptionProvider(),
                payload.metrics().inputLoudnessLufs(),
                payload.metrics().outputLoudnessLufs(),
                payload.metrics().silenceRemovedSeconds(),
                eventId);
    }
}
