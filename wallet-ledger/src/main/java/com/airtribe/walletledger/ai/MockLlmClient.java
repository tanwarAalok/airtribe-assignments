package com.airtribe.walletledger.ai;

import java.util.function.BiFunction;

/** Offline LLM: returns fixed JSON. Tests swap the responder to script answers. */
public class MockLlmClient implements LlmClient {
    public static final String DEFAULT = "{\"type\": 0}";

    private volatile BiFunction<String, String, String> responder = (system, user) -> DEFAULT;
    private volatile String lastUserMessage;

    @Override
    public String complete(String system, String user) {
        lastUserMessage = user;
        return responder.apply(system, user);
    }

    public void respondWith(String fixedJson) {
        responder = (s, u) -> fixedJson;
    }

    public void respondWith(BiFunction<String, String, String> fn) {
        responder = fn;
    }

    public String lastUserMessage() {
        return lastUserMessage;
    }
}
