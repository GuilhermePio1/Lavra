package dev.lavra.episode.persistence;

import dev.lavra.episode.domain.EpisodeBlobLayout;
import dev.lavra.episode.domain.EpisodeStatus;
import dev.lavra.episode.domain.IllegalEpisodeTransitionException;
import dev.lavra.episode.domain.UploadDeclaration;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

/**
 * An episode: the unit the whole pipeline moves through.
 *
 * <p>Holds what the client declared at upload time — filename, content type and
 * size — because {@code upload-complete} has to compare the blob that actually
 * landed against it, and {@code episode.uploaded.v1} carries the first two to
 * the worker.
 */
@Entity
@Table(name = "episodes")
@EntityListeners(AuditingEntityListener.class)
public class EpisodeEntity {

    @Id
    private UUID id;

    @Column(name = "show_id", nullable = false, updatable = false)
    private UUID showId;

    /** The creator's own title; the AI will suggest others during review. */
    @Column(name = "working_title")
    private String workingTitle;

    /**
     * Stored as text, not an ordinal: the column has a check constraint listing
     * the names, and the events and the API speak the same names. An ordinal
     * would make inserting a state in the middle of the enum a data migration.
     */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private EpisodeStatus status;

    @Column(name = "source_blob_path")
    private String sourceBlobPath;

    /** Clean audio, as reported by the worker; null until it has been produced. */
    @Column(name = "processed_blob_path")
    private String processedBlobPath;

    /** Canonical transcript (spec 0002); null until transcription finished. */
    @Column(name = "transcript_blob_path")
    private String transcriptBlobPath;

    @Column(name = "original_filename", nullable = false)
    private String originalFilename;

    @Column(name = "content_type", nullable = false)
    private String contentType;

    @Column(name = "size_bytes", nullable = false)
    private long sizeBytes;

    /** Filled by the worker's report; null until the audio has been measured. */
    @Column(name = "duration_seconds")
    private Integer durationSeconds;

    @Column(name = "failed_stage")
    private String failedStage;

    @Column(name = "error_code")
    private String errorCode;

    @Column(name = "error_message")
    private String errorMessage;

    @CreatedDate
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @LastModifiedDate
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected EpisodeEntity() {
        // for JPA
    }

    /**
     * Registers an episode that is waiting for its audio. The blob path is
     * derived here rather than taken from the request: it is the path the write
     * ticket will be signed for, and letting a caller influence it would let
     * them aim the credential somewhere else.
     */
    public EpisodeEntity(UUID showId, String workingTitle, UploadDeclaration declaration) {
        this.id = UUID.randomUUID();
        this.showId = showId;
        this.workingTitle = workingTitle;
        this.status = EpisodeStatus.PENDING_UPLOAD;
        this.sourceBlobPath = EpisodeBlobLayout.rawAudio(this.id, declaration.format());
        this.originalFilename = declaration.filename();
        this.contentType = declaration.contentType();
        this.sizeBytes = declaration.sizeBytes();
    }

    /**
     * Moves the episode along the state machine, refusing any move the domain
     * does not allow. The caller is responsible for recording the transition in
     * the history table — the entity cannot write another one.
     */
    public void transitionTo(EpisodeStatus next) {
        if (!status.canTransitionTo(next)) {
            throw new IllegalEpisodeTransitionException(id, status, next);
        }
        this.status = next;
    }

    /**
     * Records what the worker measured before it started transcribing. Duration
     * is the only thing known at that point, and it is what lets the UI say how
     * long the wait will be instead of showing a spinner (spec 0005).
     */
    public void recordMeasuredDuration(double durationSeconds) {
        this.durationSeconds = toStoredSeconds(durationSeconds);
    }

    /**
     * Records the worker's output: clean audio, transcript, and the duration
     * that the debit is computed from.
     */
    public void recordProcessedMedia(String processedBlobPath, String transcriptBlobPath, double durationSeconds) {
        this.processedBlobPath = processedBlobPath;
        this.transcriptBlobPath = transcriptBlobPath;
        this.durationSeconds = toStoredSeconds(durationSeconds);
    }

    /**
     * Records why the pipeline gave up, exactly as the worker reported it.
     *
     * <p>{@code stage} is the worker's, not this episode's: a failure while
     * transcribing can reach an episode still sitting in {@code AUDIO_PROCESSING}
     * if the progress event never arrived. The status says where the episode
     * stopped; these three say what broke.
     */
    public void recordFailure(String stage, String errorCode, String errorMessage) {
        this.failedStage = stage;
        this.errorCode = errorCode;
        this.errorMessage = errorMessage;
    }

    /**
     * The column is whole seconds and the contract is a number, so something has
     * to give. Rounding to nearest, because this value is shown to a human;
     * billing never reads it — minutes are computed from the reported duration
     * itself, where a fraction of a second still rounds a minute up.
     */
    private static int toStoredSeconds(double durationSeconds) {
        return Math.toIntExact(Math.round(durationSeconds));
    }

    /**
     * Whether the blob that landed is the one the client said it would upload.
     * Size and type both have to match: a truncated upload has the right type,
     * and a client that streams something else entirely has the right size only
     * by coincidence.
     */
    public boolean matchesDeclaration(long actualSizeBytes, String actualContentType) {
        return sizeBytes == actualSizeBytes && contentType.equalsIgnoreCase(actualContentType);
    }

    public UUID getId() {
        return id;
    }

    public UUID getShowId() {
        return showId;
    }

    public String getWorkingTitle() {
        return workingTitle;
    }

    public EpisodeStatus getStatus() {
        return status;
    }

    public String getSourceBlobPath() {
        return sourceBlobPath;
    }

    public String getProcessedBlobPath() {
        return processedBlobPath;
    }

    public String getTranscriptBlobPath() {
        return transcriptBlobPath;
    }

    public String getOriginalFilename() {
        return originalFilename;
    }

    public String getContentType() {
        return contentType;
    }

    public long getSizeBytes() {
        return sizeBytes;
    }

    public Integer getDurationSeconds() {
        return durationSeconds;
    }

    public String getFailedStage() {
        return failedStage;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
