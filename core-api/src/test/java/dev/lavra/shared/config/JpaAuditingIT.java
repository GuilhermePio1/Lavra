package dev.lavra.shared.config;

import static org.assertj.core.api.Assertions.assertThat;

import dev.lavra.identity.persistence.UserEntity;
import dev.lavra.identity.persistence.UserRepository;
import dev.lavra.show.persistence.ShowEntity;
import dev.lavra.show.persistence.ShowRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * The housekeeping timestamps come from the injected {@link Clock}, which is the
 * whole reason auditing replaced the per-entity {@code @PreUpdate} hooks: those
 * read {@code Instant.now()}, so a row written under a fixed clock got a
 * {@code created_at} from the test's clock and an {@code updated_at} from wall
 * time and contradicted itself.
 *
 * <p>Uses a clock the test can move, because a frozen one cannot tell "the
 * update was stamped from the clock" apart from "the update was never stamped".
 */
@SpringBootTest
@Testcontainers
@Import(JpaAuditingIT.SettableClockConfiguration.class)
@TestPropertySource(properties = {
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=http://localhost:8081/lavra",
        "lavra.messaging.consumer.enabled=false"
})
class JpaAuditingIT {

    private static final Instant CREATED_AT = Instant.parse("2026-07-15T10:00:00Z");
    private static final Instant UPDATED_AT = Instant.parse("2026-08-02T18:30:00Z");

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    @Autowired
    ShowRepository showRepository;

    @Autowired
    UserRepository userRepository;

    @Autowired
    SettableClock clock;

    /** {@code ShowRepository} exposes no {@code flush} on purpose (ADR-0014). */
    @PersistenceContext
    EntityManager entityManager;

    @Test
    @Transactional
    @DisplayName("both timestamps are stamped from the injected clock, not from wall time")
    void stampsFromTheInjectedClock() {
        clock.set(CREATED_AT);

        // A show needs an owner; saving one covers a second audited entity.
        UserEntity owner = userRepository.save(
                new UserEntity(UUID.randomUUID().toString(), "criador@lavra.dev", "Criador"));
        assertThat(owner.getCreatedAt()).isEqualTo(CREATED_AT);

        ShowEntity show = showRepository.save(new ShowEntity(owner.getId(), "Expulsando Demônios", null));

        assertThat(show.getCreatedAt()).isEqualTo(CREATED_AT);
        assertThat(show.getUpdatedAt()).isEqualTo(CREATED_AT);

        // The move the old @PreUpdate could not follow: same row, later clock.
        clock.set(UPDATED_AT);
        show.applyPatch("Expulsando Demônios — temporada 2", null);
        entityManager.flush();

        assertThat(show.getUpdatedAt()).isEqualTo(UPDATED_AT);
        // created_at is updatable = false, so an update must not disturb it.
        assertThat(show.getCreatedAt()).isEqualTo(CREATED_AT);
    }

    @TestConfiguration
    static class SettableClockConfiguration {

        @Bean
        @Primary
        SettableClock settableClock() {
            return new SettableClock();
        }
    }

    /** A clock the test moves by hand; {@link Clock#fixed} cannot be moved. */
    static final class SettableClock extends Clock {

        private volatile Instant instant = Instant.EPOCH;

        void set(Instant instant) {
            this.instant = instant;
        }

        @Override
        public Instant instant() {
            return instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
