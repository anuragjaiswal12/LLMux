package dev.llmux.usage;

import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.transaction.TransactionException;
import org.springframework.util.backoff.FixedBackOff;

@Configuration
public class UsageErrorConfig {

    private static final Logger log = LoggerFactory.getLogger(UsageErrorConfig.class);

    private static final long RETRY_DELAY_MS = 5_000;

    /** What happens when UsageConsumer throws. Spring Boot gives this bean to every @KafkaListener. */
    @Bean
    public DefaultErrorHandler usageErrorHandler(KafkaTemplate<String, String> kafkaTemplate){
        DeadLetterPublishingRecoverer deadLetter = new DeadLetterPublishingRecoverer(
                kafkaTemplate,
                (record, ex) -> {
                    log.error("Moving a usage event to {}: {}", UsageTopicConfig.DEAD_LETTER_TOPIC, record.value(), ex);
                    return new TopicPartition(UsageTopicConfig.DEAD_LETTER_TOPIC, 0);
                }
        );

        DefaultErrorHandler errorHandler = new DefaultErrorHandler(
                deadLetter,
                new FixedBackOff(RETRY_DELAY_MS, FixedBackOff.UNLIMITED_ATTEMPTS)
        );

        // Retry only what can fix itself. Anything else, even an error we didn't think of, goes to
        // the dead-letter topic: retried forever, it would block every event behind it.
        errorHandler.defaultFalse();
        errorHandler.addRetryableExceptions(
                TransactionException.class,                     // no connection to start or finish a transaction
                DataAccessResourceFailureException.class,       // the connection broke halfway
                RecoverableDataAccessException.class,
                TransientDataAccessException.class              // deadlock, lock timeout
        );

        return errorHandler;
    }
}
