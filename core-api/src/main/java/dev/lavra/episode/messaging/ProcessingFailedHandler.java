package dev.lavra.episode.messaging;

import dev.lavra.episode.EpisodePipelineService;
import dev.lavra.shared.messaging.ConsumedEventType;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** The worker gave up on an episode (spec 0005). */
@Component
class ProcessingFailedHandler extends EpisodeEventHandler<ProcessingFailedPayload> {

    private static final Logger log = LoggerFactory.getLogger(ProcessingFailedHandler.class);

    private final EpisodePipelineService pipeline;

    ProcessingFailedHandler(EpisodePipelineService pipeline) {
        this.pipeline = pipeline;
    }

    @Override
    public ConsumedEventType eventType() {
        return ConsumedEventType.PROCESSING_FAILED_V1;
    }

    @Override
    public Class<ProcessingFailedPayload> payloadType() {
        return ProcessingFailedPayload.class;
    }

    @Override
    void react(UUID eventId, ProcessingFailedPayload payload) {
        pipeline.processingFailed(
                payload.episodeId(), payload.stage(), payload.errorCode(), payload.errorMessage());

        // Nowhere to store it, and worth having when someone asks why an
        // episode was or was not worth reprocessing (spec 0005).
        log.info("Episode {} reported retryable={} for {} at {}, eventId={}",
                payload.episodeId(), payload.retryable(), payload.errorCode(), payload.stage(), eventId);
    }
}
