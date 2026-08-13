package dev.lavra.shared.messaging;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Validated for the same reason as {@code BlobStorageProperties}: an empty value
 * — the shape a broken secret reference takes — should stop the service at
 * startup, not at the first event the pipeline tries to publish.
 *
 * <p>There is no counterpart to the container-name pattern here. Queue names
 * are not configuration: they live in {@link EventType} and
 * {@link ConsumedEventType}, next to the schema of the event that travels on
 * them.
 *
 * @param connectionString namespace credentials; the local emulator by default,
 *                         a Key Vault secret in Azure
 * @param consumer         how this service receives (ADR-0017)
 */
@ConfigurationProperties("lavra.messaging")
@Validated
record MessagingProperties(@NotBlank String connectionString, @Valid Consumer consumer) {

    MessagingProperties {
        consumer = consumer != null ? consumer : new Consumer(true, 1);
    }

    /**
     * @param enabled            whether to subscribe at all. On everywhere the
     *                           service actually runs; off in slice tests, which
     *                           call the handlers directly and must not open a
     *                           connection to a broker that is not there. It
     *                           turns off a network client, never a rule —
     *                           nothing about authorisation or the state machine
     *                           changes with it
     * @param maxConcurrentCalls messages handled at once per queue. One by
     *                           default: the pipeline's bottleneck is the
     *                           worker, the service scales to zero (ADR-0005),
     *                           and serial consumption is the cheapest thing
     *                           that keeps up
     */
    record Consumer(boolean enabled, @Min(1) int maxConcurrentCalls) {
    }
}
