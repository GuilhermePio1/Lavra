package dev.lavra.shared.messaging;

import com.azure.messaging.servicebus.ServiceBusClientBuilder;
import java.time.Clock;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the Service Bus port. As with storage, nothing here opens a connection
 * on its own: the first send does, and the consumer only when the context
 * finishes starting.
 */
@Configuration
@EnableConfigurationProperties(MessagingProperties.class)
class MessagingConfiguration {

    @Bean(destroyMethod = "close")
    EventPublisher eventPublisher(MessagingProperties properties, Clock clock) {
        return new ServiceBusEventPublisher(clientBuilder(properties), EventMapper.create(), clock);
    }

    /**
     * Built even with the consumer switched off: the mapping from event type to
     * handler, and the check that every subscribed type has a published schema,
     * are worth having at startup whether or not anything is listening — and the
     * slice tests dispatch through it directly.
     */
    @Bean
    EventDispatcher eventDispatcher(List<EventHandler<?>> handlers) {
        return new EventDispatcher(handlers, EventMapper.create());
    }

    @Bean(destroyMethod = "stop")
    @ConditionalOnProperty(prefix = "lavra.messaging.consumer", name = "enabled",
            havingValue = "true", matchIfMissing = true)
    ServiceBusEventConsumer serviceBusEventConsumer(MessagingProperties properties, EventDispatcher dispatcher) {
        return new ServiceBusEventConsumer(
                clientBuilder(properties), dispatcher, properties.consumer().maxConcurrentCalls());
    }

    private static ServiceBusClientBuilder clientBuilder(MessagingProperties properties) {
        return new ServiceBusClientBuilder().connectionString(properties.connectionString());
    }
}
