package dev.lavra.episode.messaging;

import java.util.UUID;

/**
 * The {@code data} half of {@code processing.failed.v1} — the worker gave up on
 * this episode (spec 0005).
 *
 * <p>Field names and types are the schema's
 * ({@code contracts/events/processing.failed.v1.json}).
 *
 * @param stage      where the worker was when it broke, which is not necessarily
 *                   where the episode is: a transcription failure can reach an
 *                   episode still in {@code AUDIO_PROCESSING} when the progress
 *                   event never arrived
 * @param retryable  whether re-publishing {@code episode.uploaded} would likely
 *                   work. Not stored — there is no reprocessing endpoint yet to
 *                   consume it (spec 0005) — but logged, so the answer exists on
 *                   the day there is
 */
public record ProcessingFailedPayload(UUID episodeId,
                                      String stage,
                                      String errorCode,
                                      String errorMessage,
                                      boolean retryable) {
}
