package com.prlabs.broker.auth;

import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Bearer-token authentication and per-topic publish authorization (Task 3: Strangers).
 * Reads a JSON file mapping opaque tokens to publisher names and allowed topic lists.
 */
public final class TokenAuth {
    private static final String BEARER_PREFIX = "Bearer ";

    private final boolean enabled;
    private final Map<String, TokenIdentity> tokens;

    private TokenAuth(boolean enabled, Map<String, TokenIdentity> tokens) {
        this.enabled = enabled;
        this.tokens = tokens;
    }

    public static TokenAuth disabled() {
        return new TokenAuth(false, Map.of());
    }

    public static TokenAuth fromFile(Path tokenFile) throws IOException {
        String content = Files.readString(tokenFile, StandardCharsets.UTF_8);
        Type mapType = new TypeToken<Map<String, TokenConfigEntry>>() {}.getType();
        Map<String, TokenConfigEntry> raw;
        try {
            raw = new Gson().fromJson(content, mapType);
        } catch (JsonSyntaxException e) {
            throw new IOException("Invalid JSON in token file " + tokenFile + ": " + e.getMessage(), e);
        }

        if (raw == null) {
            throw new IOException("Token file is empty: " + tokenFile);
        }

        Map<String, TokenIdentity> parsed = new HashMap<>();
        for (Map.Entry<String, TokenConfigEntry> entry : raw.entrySet()) {
            String token = entry.getKey();
            TokenConfigEntry cfg = entry.getValue();
            if (token == null || token.isBlank() || cfg == null) {
                continue;
            }
            String publisher = (cfg.publisher == null || cfg.publisher.isBlank()) ? "unknown" : cfg.publisher;
            Set<String> allowedTopics = cfg.topics == null
                    ? Set.of()
                    : Collections.unmodifiableSet(new HashSet<>(cfg.topics));
            parsed.put(token, new TokenIdentity(publisher, allowedTopics));
        }

        return new TokenAuth(true, Collections.unmodifiableMap(parsed));
    }

    public boolean isEnabled() {
        return enabled;
    }

    public int tokenCount() {
        return tokens.size();
    }

    /**
     * Authenticates the Authorization header/metadata value without checking topic permissions yet.
     */
    public AuthLookup authenticate(String authorizationHeader) {
        if (!enabled) {
            return new AuthLookup.Valid(new TokenIdentity("anonymous", Set.of("*")));
        }
        if (authorizationHeader == null || authorizationHeader.isBlank()) {
            return new AuthLookup.Invalid("missing Authorization header");
        }
        if (authorizationHeader.length() <= BEARER_PREFIX.length()
                || !authorizationHeader.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return new AuthLookup.Invalid("Authorization header must use Bearer scheme");
        }
        String token = authorizationHeader.substring(BEARER_PREFIX.length()).trim();
        if (token.isEmpty()) {
            return new AuthLookup.Invalid("empty Bearer token");
        }
        TokenIdentity identity = tokens.get(token);
        if (identity == null) {
            return new AuthLookup.Invalid("unknown token");
        }
        return new AuthLookup.Valid(identity);
    }

    /**
     * Checks whether an authenticated publisher identity may publish to the given topic.
     */
    public boolean isTopicAllowed(TokenIdentity identity, String topic) {
        if (!enabled) {
            return true;
        }
        return identity != null && (identity.allowedTopics().contains("*") || identity.allowedTopics().contains(topic));
    }

    public record TokenIdentity(String publisher, Set<String> allowedTopics) {}

    public sealed interface AuthLookup permits AuthLookup.Valid, AuthLookup.Invalid {
        record Valid(TokenIdentity identity) implements AuthLookup {}
        record Invalid(String reason) implements AuthLookup {}
    }

    private static final class TokenConfigEntry {
        String publisher;
        List<String> topics;
    }
}
