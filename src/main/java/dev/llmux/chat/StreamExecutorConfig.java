package dev.llmux.chat;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Configuration
public class StreamExecutorConfig {

    /**
     * One new virtual thread per stream, never pooled: they're cheap, and a pool would cap
     * concurrent streams again. Named, because unnamed virtual threads log an empty thread name.
     */
    @Bean(destroyMethod = "close")       // on shutdown, waits for open streams to finish and settle
    public ExecutorService streamExecutor(){
        return Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("llmux-stream-", 0).factory()
        );
    }
}
