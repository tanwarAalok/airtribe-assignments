package com.airtribe.walletledger.ai;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.models.beta.AnthropicBeta;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.MessageCreateParams;

import java.util.stream.Collectors;

/** Claude via the official Java SDK. Server-side refusal fallbacks are on (falls back to another model if one declines). */
public class ClaudeLlmClient implements LlmClient {
    private final AnthropicClient client;
    private final String model;

    public ClaudeLlmClient(String apiKey, String model) {
        this.client = AnthropicOkHttpClient.builder().apiKey(apiKey).build();
        this.model = model;
    }

    @Override
    public String complete(String system, String user) {
        MessageCreateParams params = MessageCreateParams.builder()
                .model(model)
                .maxTokens(4096L)
                .addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01)
                .fallbacksDefault()
                .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.LOW).build())
                .system(system)
                .addUserMessage(user)
                .build();
        BetaMessage message = client.beta().messages().create(params);
        if (message.stopReason().map(r -> r.equals(BetaStopReason.REFUSAL)).orElse(false)) {
            return "{\"type\": 0}"; // treated as "can't answer" by every caller's validation
        }
        return message.content().stream()
                .flatMap(block -> block.text().stream())
                .map(t -> t.text())
                .collect(Collectors.joining());
    }
}
