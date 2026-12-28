package dev.llmux.usage;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

public class UsagePublisherTest {

    private static final UsageEvent USAGE_EVENT = new UsageEvent(
            "req-1",
            7,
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

    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    @Test
    void sendsJsonKeyedByTheVirtualKey(){
        KafkaTemplate<String, String> kafkaTemplate = mock();
        when(
                kafkaTemplate.send(
                    anyString(),
                    anyString(),
                    anyString()
                )
        ).thenReturn(new CompletableFuture<>());

        new UsagePublisher(kafkaTemplate, jsonMapper).publish(USAGE_EVENT);

        verify(kafkaTemplate).send(
                eq("llmux.usage"),
                eq("7"),             // the key id: keeps one key's events in one partition
                contains("\"requestId\":\"req-1\"")
        );
    }

    @Test
    void kafkaBeingDownNeverFailsTheRequest(){
        // Nothing listens on port 1
        Map<String, Object> config = Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "localhost:1",
                ProducerConfig.MAX_BLOCK_MS_CONFIG, 200
        );

        DefaultKafkaProducerFactory<String, String> kafkaProducerFactory = new DefaultKafkaProducerFactory<>(
                config,
                new StringSerializer(),
                new StringSerializer()
        );

        UsagePublisher usagePublisher = new UsagePublisher(new KafkaTemplate<>(kafkaProducerFactory), jsonMapper);

        try{
            assertThatCode(
                    () -> usagePublisher
                            .publish(USAGE_EVENT)
            ).doesNotThrowAnyException();
        } finally {
            kafkaProducerFactory.destroy();
        }
    }
}
