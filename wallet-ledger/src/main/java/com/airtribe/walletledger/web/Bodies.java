package com.airtribe.walletledger.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

/** Parses raw request bodies. Controllers take the body as a String because its exact bytes feed the idempotency hash. */
@Component
public class Bodies {
    private final ObjectMapper json;

    public Bodies(ObjectMapper json) {
        this.json = json;
    }

    public <T> T read(String body, Class<T> type) {
        try {
            T value = json.readValue(body == null || body.isBlank() ? "{}" : body, type);
            if (value == null) throw ApiException.badRequest("request body must be a JSON object");
            return value;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw ApiException.badRequest("invalid JSON body: " + e.getOriginalMessage());
        }
    }

    public static long requirePositive(Long amount) {
        if (amount == null || amount <= 0) {
            throw ApiException.unprocessable("INVALID_AMOUNT", "amount must be a positive integer number of paise");
        }
        return amount;
    }

    public static <T> T require(T value, String field) {
        if (value == null || (value instanceof String s && s.isBlank())) throw ApiException.badRequest(field + " is required");
        return value;
    }
}
