package dev.lavra.episode.messaging;

import java.util.UUID;

/**
 * The {@code data} half of {@code media.transcribing.v1} — the worker announcing
 * that cleanup is done and transcription is starting (spec 0005).
 *
 * <p>Field names and types are the schema's
 * ({@code contracts/events/media.transcribing.v1.json}), and the message is
 * validated against it before this record is built, so what arrives here has
 * already been checked against the contract rather than merely parsed.
 *
 * @param durationSeconds duration of the clean audio; carried so the UI can
 *                        estimate the wait, not to be billed — the completion
 *                        event is what the debit reads
 */
public record MediaTranscribingPayload(UUID episodeId, double durationSeconds) {
}
