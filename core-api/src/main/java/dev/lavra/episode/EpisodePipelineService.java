package dev.lavra.episode;

import dev.lavra.episode.domain.EpisodeStatus;
import dev.lavra.episode.domain.UnknownEpisodeException;
import dev.lavra.episode.persistence.EpisodeEntity;
import dev.lavra.episode.persistence.EpisodeQueries;
import dev.lavra.episode.persistence.EpisodeRepository;
import dev.lavra.episode.persistence.EpisodeStateTransitionEntity;
import dev.lavra.episode.persistence.EpisodeTransitionRepository;
import dev.lavra.identity.IdentityService;
import java.time.Clock;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The half of an episode's life that the worker drives: what the pipeline
 * reports back, turned into state (spec 0005).
 *
 * <p>The sibling of {@link EpisodeService}, and its opposite in one way that
 * matters. There, ownership is a parameter of every method, because every call
 * comes from a request. Here nothing comes from a request: these methods run on
 * a message from our own worker, whose authority is the network it arrived on
 * and not a token. The authorisation for this work happened when the upload was
 * accepted.
 *
 * <p>Every method is idempotent by looking at where the episode is, and quietly
 * does nothing when it is somewhere else. Redelivery is how an at-least-once
 * broker works normally, so a repeat is a no-op and not an error.
 */
@Service
public class EpisodePipelineService {

    private static final Logger log = LoggerFactory.getLogger(EpisodePipelineService.class);

    private final EpisodeRepository episodeRepository;
    private final EpisodeTransitionRepository transitionRepository;
    private final EpisodeQueries episodeQueries;
    private final IdentityService identityService;
    private final Clock clock;

    EpisodePipelineService(EpisodeRepository episodeRepository,
                           EpisodeTransitionRepository transitionRepository,
                           EpisodeQueries episodeQueries,
                           IdentityService identityService,
                           Clock clock) {
        this.episodeRepository = episodeRepository;
        this.transitionRepository = transitionRepository;
        this.episodeQueries = episodeQueries;
        this.identityService = identityService;
        this.clock = clock;
    }

    /**
     * The worker finished cleaning the audio and is about to transcribe.
     *
     * <p>Best-effort by design: this event may be lost, late or duplicated, and
     * nothing downstream waits for it. It buys the UI a real state during the
     * longest stage of the pipeline, and that is all it buys.
     *
     * @param durationSeconds duration of the clean audio, stored so the wait can
     *                        be estimated; the debit later uses the value the
     *                        completion event reports
     * @throws UnknownEpisodeException if no such episode exists
     */
    @Transactional
    public void transcriptionStarted(UUID episodeId, double durationSeconds) {
        EpisodeEntity episode = pipelineEpisode(episodeId);

        if (episode.getStatus() != EpisodeStatus.AUDIO_PROCESSING) {
            // Arrived after the completion event, or a second time. Either way
            // the episode has moved on and there is nothing to announce.
            log.debug("Ignoring transcription progress for episode {} in {}", episodeId, episode.getStatus());
            return;
        }

        episode.recordMeasuredDuration(durationSeconds);
        transition(episode, EpisodeStatus.TRANSCRIBING, "transcription started");
    }

    /**
     * The worker finished: clean audio and transcript are in the blob.
     *
     * <p>Accepts two starting states, which is what makes the progress event
     * dispensable. From {@code TRANSCRIBING} this is one move; from
     * {@code AUDIO_PROCESSING} — the progress event never arrived — it is two,
     * recorded at the same instant, with the first marked as reported after the
     * fact so the history does not claim a measurement nobody made.
     *
     * <p>The debit comes last and never refuses: the minutes were already spent.
     * Going over the limit leaves the balance negative and stops the next
     * upload, not this episode (spec 0004).
     *
     * @throws UnknownEpisodeException if no such episode exists
     */
    @Transactional
    public void mediaProcessed(UUID episodeId,
                               String cleanAudioBlobPath,
                               String transcriptBlobPath,
                               double durationSeconds) {
        EpisodeEntity episode = pipelineEpisode(episodeId);
        EpisodeStatus wasIn = episode.getStatus();

        if (wasIn != EpisodeStatus.AUDIO_PROCESSING && wasIn != EpisodeStatus.TRANSCRIBING) {
            log.debug("Ignoring media completion for episode {} in {}", episodeId, wasIn);
            return;
        }

        episode.recordProcessedMedia(cleanAudioBlobPath, transcriptBlobPath, durationSeconds);

        if (wasIn == EpisodeStatus.AUDIO_PROCESSING) {
            transition(episode, EpisodeStatus.TRANSCRIBING, "transcription reported complete");
        }
        transition(episode, EpisodeStatus.GENERATING, "media processed; generating content");

        identityService.debitProcessedMinutes(owner(episodeId), episodeId, durationSeconds);
    }

    /**
     * The worker gave up. The stage, code and message are stored as reported —
     * the worker knows what broke, this service only knows where the episode
     * was standing when it did.
     *
     * <p>An episode not in a state that can fail is a redundant report, not an
     * incident: logged and dropped, never dead-lettered, because there is
     * nothing an operator could do with it.
     *
     * @throws UnknownEpisodeException if no such episode exists
     */
    @Transactional
    public void processingFailed(UUID episodeId, String stage, String errorCode, String errorMessage) {
        EpisodeEntity episode = pipelineEpisode(episodeId);

        if (!episode.getStatus().canTransitionTo(EpisodeStatus.FAILED)) {
            log.warn("Failure reported for episode {} in {} ({} at {}); nothing to fail",
                    episodeId, episode.getStatus(), errorCode, stage);
            return;
        }

        episode.recordFailure(stage, errorCode, errorMessage);
        transition(episode, EpisodeStatus.FAILED, "worker reported " + errorCode + " at " + stage);
        log.info("Episode {} failed: {} at {}", episodeId, errorCode, stage);
    }

    private UUID owner(UUID episodeId) {
        return episodeQueries.ownerOf(episodeId)
                // The episode was just read under lock, so its show and owner
                // exist: getting here means someone deleted a show mid-message.
                .orElseThrow(() -> new IllegalStateException("Episode " + episodeId + " has no owner"));
    }

    /** Moves the episode and records the move in the same breath. */
    private void transition(EpisodeEntity episode, EpisodeStatus next, String reason) {
        EpisodeStatus previous = episode.getStatus();
        episode.transitionTo(next);
        transitionRepository.save(new EpisodeStateTransitionEntity(
                episode.getId(), previous, next, reason, clock.instant()));
    }

    private EpisodeEntity pipelineEpisode(UUID episodeId) {
        return episodeRepository.findForPipeline(episodeId)
                .orElseThrow(() -> new UnknownEpisodeException(episodeId));
    }
}
