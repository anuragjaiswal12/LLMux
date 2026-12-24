package dev.llmux.chat;

import dev.llmux.api.dto.Usage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * One stream's chunks on their way to the client: puts back the model name the client asked for,
 * keeps the usage for billing, and hides the usage chunk from clients that didn't ask for it.
 * One per stream, used by one thread.
 */
public class StreamState {
    private final JsonMapper jsonMapper;
    private final String clientModel;
    private final boolean clientWantsUsage;

    private Usage usage;
    private boolean started;
    private final StringBuilder completionText = new StringBuilder();

    public StreamState(JsonMapper jsonMapper, String clientModel, boolean clientWantsUsage){
        this.jsonMapper = jsonMapper;
        this.clientModel = clientModel;
        this.clientWantsUsage = clientWantsUsage;
    }

    /** The chunk to send to the client, or null to send nothing. */
    String process(String payload){
        started = true;     // the provider has answered, so from here on it bills
        JsonNode node = jsonMapper.readTree(payload);
        if(!(node instanceof ObjectNode chunk)){
            return payload;     // not a chunk object: nothing to rewrite
        }

        // Keep the streamed text: what gets counted when the provider sends no usage
        for(JsonNode choice: chunk.path("choices")){
            JsonNode content = choice.path("delta").path("content");
            if(content.isString()){
                completionText.append(content.asString());
            }
        }

        JsonNode usageNode = chunk.get("usage");
        boolean hasUsage = usageNode != null && !usageNode.isNull();

        if(hasUsage){
            // Last one wins: some providers send a running total on every chunk
            usage = jsonMapper.treeToValue(usageNode, Usage.class);
        }

        if(!clientWantsUsage){
            // The usage is only there because LLMux asked for it
            if(hasUsage && chunk.path("choices").isEmpty()){
                return null;
            }
            chunk.remove("usage");  // the "usage": null on ordinary chunks
        }

        // The client sees the model name it sent, as on the non-streaming path
        if(chunk.has("model")){
            chunk.put("model", clientModel);
        }
        return jsonMapper.writeValueAsString(chunk);
    }

    /** Usage from the provider, or null if it never sent any. */
    Usage usage(){
        return usage;
    }

    /** Everything the client was sent as content, for counting. */
    String completionText(){
        return completionText.toString();
    }

    /** Whether any chunk arrived. If none did, the provider never answered and there's nothing to charge. */
    boolean started(){
        return started;
    }
}
