package dev.lavra.shared.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.azure.core.util.BinaryData;
import com.azure.messaging.servicebus.ServiceBusClientBuilder;
import com.azure.messaging.servicebus.ServiceBusMessage;
import com.azure.messaging.servicebus.ServiceBusReceivedMessage;
import com.azure.messaging.servicebus.ServiceBusReceiverClient;
import com.azure.messaging.servicebus.ServiceBusSenderClient;
import com.azure.messaging.servicebus.models.SubQueue;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.azure.ServiceBusEmulatorContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * The consumer against a real Azure Service Bus emulator: proves that the queues
 * it subscribes to exist, that a handled message leaves the queue, and that a
 * dead letter really lands in the dead-letter queue with its reason attached.
 *
 * <p>The sibling of {@code ServiceBusEventPublisherEmulatorIT}, and the reason
 * ADR-0017 insists this test exists even though it does not run in
 * {@code gradle test}: everything else about consumption is verified against the
 * dispatcher, which knows nothing about queues. A queue renamed in
 * {@code infra/servicebus-config.json} and not in {@code ConsumedEventType}
 * would pass every other test in this suite and fail here.
 *
 * <p>Tagged {@code emulator} — it drags a SQL Server container along. Run it
 * with {@code gradle emulatorTest}, and after any change to the consumer or to
 * the queue names.
 */
@Tag("emulator")
@Testcontainers
class ServiceBusEventConsumerEmulatorIT {

    private static final Network NETWORK = Network.newNetwork();

    @Container
    static final MSSQLServerContainer SQL_SERVER =
            new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest")
                    .acceptLicense()
                    .withNetwork(NETWORK);

    @Container
    static final ServiceBusEmulatorContainer SERVICE_BUS =
            new ServiceBusEmulatorContainer("mcr.microsoft.com/azure-messaging/servicebus-emulator:2.0.1")
                    .acceptLicense()
                    .withNetwork(NETWORK)
                    .withConfig(emulatorConfig())
                    .withMsSqlServerContainer(SQL_SERVER);

    private final List<UUID> handled = new CopyOnWriteArrayList<>();
    private ServiceBusEventConsumer consumer;

    @AfterEach
    void stopConsumer() {
        if (consumer != null) {
            consumer.stop();
        }
    }

    @Test
    @DisplayName("a message on the queue reaches its handler and is completed")
    void consumesAndCompletes() {
        UUID episodeId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        send(ConsumedEventType.MEDIA_TRANSCRIBING_V1.queue(), transcribing(eventId, episodeId, 1830));

        start();

        await().atMost(Duration.ofSeconds(30)).until(() -> handled.contains(eventId));
        // Completed, not abandoned: nothing comes back.
        assertThat(peek(ConsumedEventType.MEDIA_TRANSCRIBING_V1.queue())).isEmpty();
    }

    @Test
    @DisplayName("a message the dispatcher rejects lands in the dead-letter queue, with its reason")
    void deadLettersPoison() {
        send(ConsumedEventType.MEDIA_TRANSCRIBING_V1.queue(), "{ not json at all");

        start();

        List<ServiceBusReceivedMessage> dead = await().atMost(Duration.ofSeconds(30))
                .until(() -> deadLettered(ConsumedEventType.MEDIA_TRANSCRIBING_V1.queue()), list -> !list.isEmpty());

        assertThat(dead).hasSize(1);
        assertThat(dead.getFirst().getDeadLetterReason()).isEqualTo("MALFORMED_JSON");
        assertThat(handled).isEmpty();
    }

    /**
     * Subscribes to all three queues, so a name this service listens on that the
     * broker does not have fails here rather than in production.
     */
    private void start() {
        EventDispatcher dispatcher = new EventDispatcher(
                List.of(new RecordingHandler(ConsumedEventType.MEDIA_TRANSCRIBING_V1),
                        new RecordingHandler(ConsumedEventType.MEDIA_PROCESSED_V1),
                        new RecordingHandler(ConsumedEventType.PROCESSING_FAILED_V1)),
                EventMapper.create());
        consumer = new ServiceBusEventConsumer(clientBuilder(), dispatcher, 1);
        consumer.start();
    }

    private void send(String queue, String body) {
        try (ServiceBusSenderClient sender = clientBuilder().sender().queueName(queue).buildClient()) {
            sender.sendMessage(new ServiceBusMessage(BinaryData.fromString(body)).setContentType("application/json"));
        }
    }

    private List<ServiceBusReceivedMessage> peek(String queue) {
        try (ServiceBusReceiverClient receiver = clientBuilder().receiver().queueName(queue).buildClient()) {
            return receiver.receiveMessages(1, Duration.ofSeconds(3)).stream().toList();
        }
    }

    private List<ServiceBusReceivedMessage> deadLettered(String queue) {
        try (ServiceBusReceiverClient receiver = clientBuilder().receiver()
                .queueName(queue)
                .subQueue(SubQueue.DEAD_LETTER_QUEUE)
                .buildClient()) {
            return receiver.receiveMessages(1, Duration.ofSeconds(3)).stream().toList();
        }
    }

    private static ServiceBusClientBuilder clientBuilder() {
        return new ServiceBusClientBuilder().connectionString(SERVICE_BUS.getConnectionString());
    }

    private static String transcribing(UUID eventId, UUID episodeId, double durationSeconds) {
        return """
                {
                  "eventId": "%s",
                  "eventType": "media.transcribing.v1",
                  "occurredAt": "2026-08-11T10:00:00Z",
                  "data": { "episodeId": "%s", "durationSeconds": %s }
                }
                """.formatted(eventId, episodeId, durationSeconds);
    }

    private static Transferable emulatorConfig() {
        try {
            return Transferable.of(Files.readString(Path.of("..", "infra", "servicebus-config.json")));
        } catch (IOException e) {
            throw new IllegalStateException("Could not read infra/servicebus-config.json", e);
        }
    }

    /** Accepts anything the schema allows and only remembers that it arrived. */
    private final class RecordingHandler implements EventHandler<Object> {

        private final ConsumedEventType type;

        private RecordingHandler(ConsumedEventType type) {
            this.type = type;
        }

        @Override
        public ConsumedEventType eventType() {
            return type;
        }

        @Override
        public Class<Object> payloadType() {
            return Object.class;
        }

        @Override
        public void handle(UUID eventId, Object payload) {
            handled.add(eventId);
        }
    }
}
