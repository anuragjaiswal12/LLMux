package dev.llmux.chat;

import dev.llmux.api.dto.Usage;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

public class StreamStateTest {

    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    private static final String CONTENT = """
            {"id":"c1","model":"provider-name","choices":[{"index":0,"delta":{"content":"Hi"}}],"usage":null}""";

    private static final String USAGE = """
            {"id":"c1","model":"provider-name","choices":[],
            "usage":{"prompt_tokens":12,"completion_tokens":5,"total_tokens":17,"prompt_tokens_details":{"cached_tokens":0}}}""";

    @Test
    void putsBackTheClientsModelName(){
        String chunk = new StreamState(
                jsonMapper,
                "llama3.2:1b",
                false
        ).process(CONTENT);

        assertThat(chunk)
                .contains("\"model\":\"llama3.2:1b\"")
                .doesNotContain("provider-name")
                .contains("\"content\":\"Hi\"");    // everything else forwarded untouched
    }

    @Test
    void keepsTheUsageForBilling(){
        StreamState streamState = new StreamState(jsonMapper, "m", true);

        streamState.process(CONTENT);
        streamState.process(USAGE);

        assertThat(streamState.usage()).isEqualTo(new Usage(12, 5, 17));
    }

    @Test
    void hidesTheUsageChunkFromClientsThatDidNotAsk(){
        StreamState streamState = new StreamState(jsonMapper, "m", false);

        assertThat(streamState.process(CONTENT)).doesNotContain("usage");
        assertThat(streamState.process(USAGE)).isNull();
        assertThat(streamState.usage().completionTokens()).isEqualTo(5);     // hidden, but still billed
    }

    @Test
    void forwardsTheUsageChunkWhenAsked(){
        StreamState streamState = new StreamState(jsonMapper, "m", true);

        assertThat(streamState.process(USAGE)).contains("\"completion_tokens\":5");
    }

    @Test
    void noUsageChunkMeansNoUsage(){
        StreamState streamState = new StreamState(jsonMapper, "m", false);

        streamState.process(CONTENT);

        assertThat(streamState.usage()).isNull();
    }

    @Test
    void keepsTheStreamedTextForCounting(){
        StreamState streamState = new StreamState(jsonMapper, "m", false);

        streamState.process(CONTENT);
        streamState.process("""
                {"id":"c1","model":"provider-name","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""");
        streamState.process(CONTENT);

        assertThat(streamState.completionText()).isEqualTo("HiHi");     // the empty final delta adds nothing
    }

    @Test
    void startedOnlyOnceAChunkArrives(){
        StreamState state = new StreamState(jsonMapper, "m", false);
        assertThat(state.started()).isFalse();

        state.process(CONTENT);

        assertThat(state.started()).isTrue();
    }
}
