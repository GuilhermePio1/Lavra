package dev.lavra.episode.messaging;

import java.util.UUID;

/**
 * The {@code data} half of {@code media.processed.v1} — clean audio and
 * transcript are in the blob, and the episode may go on to content generation
 * (spec 0005).
 *
 * <p>Field names and types are the schema's
 * ({@code contracts/events/media.processed.v1.json}).
 *
 * <p>{@code metrics} and {@code transcriptionProvider} are carried without being
 * stored: no column holds them and nothing reads them yet, so they go to the log
 * (spec 0005). They are still modelled here rather than ignored — the payload
 * type is how this service states what it knows the message contains, and a
 * field that exists in the contract and not in the type is a field nobody
 * remembers to use.
 *
 * @param durationSeconds duration of the clean audio; the debit is computed from
 *                        this value
 */
public record MediaProcessedPayload(UUID episodeId,
                                    String cleanAudioBlobPath,
                                    String transcriptBlobPath,
                                    double durationSeconds,
                                    Metrics metrics,
                                    String transcriptionProvider) {

    /** What the cleanup chain of spec 0002 measured, for the log. */
    public record Metrics(double inputLoudnessLufs,
                          double outputLoudnessLufs,
                          double silenceRemovedSeconds,
                          Boolean noiseReductionApplied) {
    }
}
