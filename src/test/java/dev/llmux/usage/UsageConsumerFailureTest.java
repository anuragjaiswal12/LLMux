package dev.llmux.usage;

import dev.llmux.IntegrationTest;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.CannotCreateTransactionException;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

// Its own group, so consumers from other test classes can't take these events first
@TestPropertySource(properties = "spring.kafka.consumer.group-id=usage-failure-test")
public class UsageConsumerFailureTest extends IntegrationTest {

    @MockitoBean
    UsageLogService usageLogService;        // fails on demand
    @Autowired
    UsagePublisher usagePublisher;
    @Autowired
    KafkaTemplate<String, String> kafkaTemplate;
    @Autowired
    ConsumerFactory<String, String> consumerFactory;

    @Test
    void anEventIsRetriedUntilTheDatabaseIsBack(){
        UsageEvent usageEvent = event();
        CannotCreateTransactionException down = new CannotCreateTransactionException("PostgreSQL is down");
        doThrow(down).doThrow(down).doNothing().when(usageLogService).save(usageEvent);

        usagePublisher.publish(usageEvent);

        // Two failures, 5 s apart, then it works
        verify(usageLogService, timeout(40_000).times(3)).save(usageEvent);
    }

    @Test
    void anUnreadableEventIsSetAsideAndTheNextOneIsSaved(){
        String unreadable = "jot json " + UUID.randomUUID();
        UsageEvent next = event();

        // The same key, so both are in the same partition, one behind the other
        kafkaTemplate.send(UsageTopicConfig.TOPIC, "1", unreadable);
        usagePublisher.publish(next);

        verify(usageLogService, timeout(40_000)).save(next);
        assertThat(isInDeadLetterTopic(unreadable)).isTrue();
    }

    @Test
    void anEventTheDatabaseRejectsIsSetAside(){
        UsageEvent usageEvent = event();
        doThrow(new DataIntegrityViolationException("no such key")).when(usageLogService).save(usageEvent);

        usagePublisher.publish(usageEvent);

        assertThat(isInDeadLetterTopic(usageEvent.requestId())).isTrue();
    }

    private UsageEvent event(){
        return new UsageEvent(
                UUID.randomUUID().toString(),
                1,
                1,
                "m",
                "ollama",
                UsageEvent.SUCCESS,
                10,
                5,
                20,
                false,
                100,
                Instant.now()
        );
    }

    /** Reads the dead-letter topic from the start until the text shows up, for up to 40 s. */
    private boolean isInDeadLetterTopic(String text){
        TopicPartition topicPartition = new TopicPartition(UsageTopicConfig.DEAD_LETTER_TOPIC, 0);
        try(Consumer<String, String> consumer = consumerFactory.createConsumer("dead-letter-test", "")){
            consumer.assign(List.of(topicPartition));
            consumer.seekToBeginning(List.of(topicPartition));
            for(int i = 0; i < 80; i++){
                for(ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))){
                    if(record.value().contains(text)){
                        return true;
                    }
                }
            }
        }
        return false;
    }
}
