package com.airtribe.walletledger.ai;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The one small seam to any LLM provider. Returns the model's raw text; callers validate it. */
public interface LlmClient {
    String complete(String system, String user);

    @Configuration
    class Config {
        /** Real Claude when ANTHROPIC_API_KEY is set; otherwise the offline mock (tests, demos without a key). */
        @Bean
        LlmClient llmClient(org.springframework.core.env.Environment env) {
            String key = env.getProperty("ANTHROPIC_API_KEY");
            if (key != null && !key.isBlank()) {
                return new ClaudeLlmClient(key, env.getProperty("app.llm.model", "claude-opus-5-5"));
            }
            return new MockLlmClient();
        }
    }
}
