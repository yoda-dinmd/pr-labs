package com.prlabs.broker.model;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonDeserializer;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonSerializer;

import java.time.Instant;

/**
 * Immutable domain representation of a broker message shared by both Part 1 (HTTP) and Part 2 (gRPC).
 */
public record BrokerMessage(
        long id,
        String topic,
        String sender,
        String body,
        Instant time
) {
    /**
     * Compact single-line Gson instance for HTTP responses, NDJSON streaming, and disk storage.
     * Serializes Instant as ISO-8601 UTC strings (e.g., "2026-12-10T10:30:00.123Z").
     */
    public static final Gson GSON = new GsonBuilder()
            .disableHtmlEscaping()
            .registerTypeAdapter(Instant.class,
                    (JsonSerializer<Instant>) (src, typeOfSrc, context) ->
                            src == null ? null : new JsonPrimitive(src.toString()))
            .registerTypeAdapter(Instant.class,
                    (JsonDeserializer<Instant>) (json, typeOfT, context) ->
                            json == null || json.isJsonNull() ? null : Instant.parse(json.getAsString()))
            .create();

    public String toJsonLine() {
        return GSON.toJson(this);
    }
}
