package dev.lavra.episode.messaging;

import dev.lavra.episode.EpisodePipelineService;
import dev.lavra.shared.messaging.ConsumedEventType;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Progress: the worker started transcribing (spec 0005). */
@Component
class MediaTranscribingHandler extends EpisodeEventHandler<MediaTranscribingPayload> {

    private final EpisodePipelineService pipeline;

    MediaTranscribingHandler(EpisodePipelineService pipeline) {
        this.pipeline = pipeline;
    }

    @Override
    public ConsumedEventType eventType() {
        return ConsumedEventType.MEDIA_TRANSCRIBING_V1;
    }

    @Override
    public Class<MediaTranscribingPayload> payloadType() {
        return MediaTranscribingPayload.class;
    }

    @Override
    void react(UUID eventId, MediaTranscribingPayload payload) {
        requireBillableDuration(payload.episodeId(), payload.durationSeconds());
        pipeline.transcriptionStarted(payload.episodeId(), payload.durationSeconds());
    }
}
