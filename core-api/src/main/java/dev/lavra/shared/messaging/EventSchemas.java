package dev.lavra.shared.messaging;

import com.networknt.schema.Error;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The schemas in {@code contracts/events/}, as the service sees them.
 *
 * <p>They are read from the contract directory itself (the build copies it onto
 * the classpath), so there is no second copy to drift: editing a schema changes
 * what the service accepts, immediately.
 *
 * <p>Main sources rather than test since ADR-0017: an incoming message is
 * validated against its schema before any handler sees it, which is what makes
 * "payload outside the contract goes to the DLQ" a fact rather than an
 * approximation of one. The tests keep using the very same class.
 */
public final class EventSchemas {

    private static final SchemaRegistry REGISTRY =
            SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);

    private static final Map<String, Schema> CACHE = new ConcurrentHashMap<>();

    private EventSchemas() {
    }

    /**
     * Validation errors for this JSON against the schema of its event type.
     *
     * @throws IllegalArgumentException if no schema is published for that type —
     *                                  a message the service has no contract for
     *                                  is not one a retry could fix
     */
    static List<Error> validate(String eventType, String json) {
        return schemaOf(eventType).validate(json, InputFormat.JSON);
    }

    /**
     * Loads the schema for this event type, so that a missing one is a startup
     * failure instead of a message that keeps failing in a way that looks
     * transient.
     *
     * @throws IllegalArgumentException if no schema is published for that type
     */
    public static void requirePublished(String eventType) {
        schemaOf(eventType);
    }

    /**
     * Fails loudly if the JSON does not satisfy the published contract.
     *
     * <p>For the tests in this package, and package-private so it stays that
     * way: it throws an {@link AssertionError}, which a test runner reports as a
     * failure but which {@code ServiceBusEventConsumer} would not catch. The
     * consuming path uses {@link #validate} instead, where a violation is a
     * return value rather than something thrown.
     */
    static void assertValid(String eventType, String json) {
        List<Error> errors = validate(eventType, json);
        if (!errors.isEmpty()) {
            throw new AssertionError("Message does not satisfy %s.json:%n%s%n%nMessage was:%n%s"
                    .formatted(eventType, errors, json));
        }
    }

    private static Schema schemaOf(String eventType) {
        return CACHE.computeIfAbsent(eventType, type -> {
            String resource = "contracts/events/%s.json".formatted(type);
            try (InputStream schema = EventSchemas.class.getClassLoader().getResourceAsStream(resource)) {
                if (schema == null) {
                    throw new IllegalArgumentException(
                            "No schema on the classpath for " + type + " (expected " + resource + ")");
                }
                return REGISTRY.getSchema(schema);
            } catch (java.io.IOException e) {
                throw new IllegalStateException("Could not read " + resource, e);
            }
        });
    }
}
