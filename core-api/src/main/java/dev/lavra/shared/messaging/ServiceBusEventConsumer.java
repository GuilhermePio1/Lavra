package dev.lavra.shared.messaging;

import com.azure.messaging.servicebus.ServiceBusClientBuilder;
import com.azure.messaging.servicebus.ServiceBusErrorContext;
import com.azure.messaging.servicebus.ServiceBusProcessorClient;
import com.azure.messaging.servicebus.ServiceBusReceivedMessage;
import com.azure.messaging.servicebus.ServiceBusReceivedMessageContext;
import com.azure.messaging.servicebus.models.DeadLetterOptions;
import com.azure.messaging.servicebus.models.ServiceBusReceiveMode;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * Receives from Azure Service Bus — the emulator locally, the real namespace in
 * Azure — and applies to each message the verdict of {@link EventDispatcher}.
 *
 * <p>The counterpart of {@code ServiceBusEventPublisher}, and the other end of
 * the same boundary: this class is where the SDK stops. It decides nothing
 * about a message beyond how to settle what the dispatcher already decided.
 *
 * <p>Auto-complete is off. With it on, a handler that threw would still have its
 * message completed — the loudest possible way to lose an episode silently.
 */
class ServiceBusEventConsumer implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ServiceBusEventConsumer.class);

    private final ServiceBusClientBuilder clientBuilder;
    private final EventDispatcher dispatcher;
    private final int maxConcurrentCalls;

    private final List<ServiceBusProcessorClient> processors = new ArrayList<>();
    private volatile boolean running;

    ServiceBusEventConsumer(ServiceBusClientBuilder clientBuilder, EventDispatcher dispatcher, int maxConcurrentCalls) {
        this.clientBuilder = clientBuilder;
        this.dispatcher = dispatcher;
        this.maxConcurrentCalls = maxConcurrentCalls;
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        for (ConsumedEventType type : dispatcher.subscribedTypes()) {
            ServiceBusProcessorClient processor = clientBuilder.processor()
                    .queueName(type.queue())
                    .receiveMode(ServiceBusReceiveMode.PEEK_LOCK)
                    .disableAutoComplete()
                    .maxConcurrentCalls(maxConcurrentCalls)
                    .processMessage(context -> settle(type, context))
                    .processError(error -> logBrokerError(type, error))
                    .buildProcessorClient();
            processor.start();
            processors.add(processor);
            log.info("Listening for {} on queue '{}'", type.wireName(), type.queue());
        }
        running = true;
    }

    /**
     * One message: ask what should happen to it, then make that happen.
     *
     * <p>Settlement comes after the dispatcher returns, which means after the
     * handler's transaction has committed. Failing in between redelivers a
     * message whose work is already done, and the handlers are written so that
     * this is a quiet no-op — the trade the spec makes on purpose, since the
     * opposite order would lose the work instead of repeating the message.
     */
    private void settle(ConsumedEventType type, ServiceBusReceivedMessageContext context) {
        ServiceBusReceivedMessage message = context.getMessage();
        Settlement settlement;
        try {
            settlement = dispatcher.dispatch(type, message.getBody().toString());
        } catch (RuntimeException unexpected) {
            // The dispatcher classifies everything a handler throws, so getting
            // here means it broke itself. Abandoning is the safe reading.
            log.error("Dispatcher failed on messageId={} from queue '{}'", message.getMessageId(), type.queue(),
                    unexpected);
            settlement = Settlement.abandon();
        }

        try {
            switch (settlement.disposition()) {
                case COMPLETE -> context.complete();
                case ABANDON -> context.abandon();
                case DEAD_LETTER -> context.deadLetter(new DeadLetterOptions()
                        .setDeadLetterReason(settlement.reason())
                        .setDeadLetterErrorDescription(settlement.description()));
            }
        } catch (RuntimeException settlementFailed) {
            // The lock expired, or the broker went away between the work and
            // the acknowledgement. Nothing to do but let the lock lapse: the
            // message comes back and the handlers are idempotent.
            log.warn("Could not settle messageId={} from queue '{}' as {}",
                    message.getMessageId(), type.queue(), settlement.disposition(), settlementFailed);
        }
    }

    /**
     * Broker-level trouble — a connection that dropped, credentials the
     * namespace refused. Not about any one message, and not something to react
     * to: the processor reconnects on its own.
     */
    private void logBrokerError(ConsumedEventType type, ServiceBusErrorContext error) {
        log.error("Service Bus error on queue '{}' (source {})",
                type.queue(), error.getErrorSource(), error.getException());
    }

    @Override
    public synchronized void stop() {
        processors.forEach(ServiceBusProcessorClient::close);
        processors.clear();
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /**
     * Last to start and first to stop: the web layer and the database are up
     * before the first message arrives, and messages stop arriving before they
     * go away.
     */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }
}
