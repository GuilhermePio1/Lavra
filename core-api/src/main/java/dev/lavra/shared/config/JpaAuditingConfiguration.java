package dev.lavra.shared.config;

import java.time.Clock;
import java.util.Optional;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;

/**
 * Stamps {@code created_at} and {@code updated_at} from the injected
 * {@link Clock}, not from {@code Instant.now()}.
 *
 * <p>Every entity that carries the pair used to repeat the same
 * {@code @PreUpdate} hook reading the system clock, which left a row able to
 * contradict itself under a fixed clock: {@code created_at} came from the
 * service's {@code Clock} and {@code updated_at} from wall time. One provider,
 * one source of time, and the timestamps stay deterministic in tests.
 *
 * <p>This covers housekeeping columns only. A timestamp that is itself a
 * business fact — when a state transition happened, when a voice profile was
 * edited — stays an explicit argument written by the service, where the domain
 * can see it.
 */
@Configuration
@EnableJpaAuditing(dateTimeProviderRef = "clockDateTimeProvider")
class JpaAuditingConfiguration {

    @Bean
    DateTimeProvider clockDateTimeProvider(Clock clock) {
        return () -> Optional.of(clock.instant());
    }
}
