package com.prlabs.broker.http;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import com.prlabs.broker.auth.TokenAuth;
import com.prlabs.broker.core.BrokerCore;
import com.prlabs.broker.core.Subscriber;
import com.prlabs.broker.logging.BrokerLogger;
import com.prlabs.broker.model.BrokerMessage;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Part 1 HTTP Message Broker built exclusively on Java's standard-library
 * {@link com.sun.net.httpserver.HttpServer} (no web frameworks).
 *
 * Endpoints:
 *   POST /topics/{topic}/messages -> 202 Accepted + JSON message
 *   GET  /topics/{topic}/stream   -> 200 OK + chunked NDJSON stream
 *   GET  /topics                  -> 200 OK + JSON map of topic -> count
 */
public final class HttpBrokerServer {
    private static final int MAX_REQUEST_BODY_BYTES = 1024 * 1024; // 1 MiB safety limit
    private static final String JSON_CONTENT_TYPE = "application/json; charset=utf-8";
    private static final String NDJSON_CONTENT_TYPE = "application/x-ndjson; charset=utf-8";

    private final String host;
    private final int port;
    private final BrokerCore brokerCore;
    private final TokenAuth tokenAuth;
    private final BrokerLogger logger;
    private final HttpServer server;
    private final ExecutorService executor;

    public HttpBrokerServer(
            String host,
            int port,
            BrokerCore brokerCore,
            TokenAuth tokenAuth,
            BrokerLogger logger
    ) throws IOException {
        this.host = host;
        this.port = port;
        this.brokerCore = brokerCore;
        this.tokenAuth = tokenAuth;
        this.logger = logger;
        this.server = HttpServer.create(new InetSocketAddress(host, port), 0);
        // Java 25 virtual threads allow many concurrent long-lived streaming subscribers cheaply.
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.server.setExecutor(this.executor);
        this.server.createContext("/", this::handleExchange);
    }

    public void start() {
        server.start();
        logger.logInfo("HTTP broker listening on http://" + host + ":" + port
                + " (auth=" + (tokenAuth.isEnabled() ? "enabled" : "disabled") + ")");
    }

    public void stop() {
        server.stop(1);
        executor.shutdownNow();
        logger.logInfo("HTTP broker stopped");
    }

    private void handleExchange(HttpExchange exchange) {
        String client = formatClientAddress(exchange.getRemoteAddress());
        String method = exchange.getRequestMethod();
        String rawPath = exchange.getRequestURI().getRawPath();

        try {
            if ("/topics".equals(rawPath)) {
                if (!"GET".equalsIgnoreCase(method)) {
                    exchange.getResponseHeaders().set("Allow", "GET");
                    sendJsonError(exchange, 405, "Method " + method + " not allowed on /topics");
                    logger.logRequest(client, "-", null, "405 Method Not Allowed (" + method + " /topics)");
                    return;
                }
                handleListTopics(exchange, client);
                return;
            }

            if (rawPath != null && rawPath.startsWith("/topics/")) {
                String rest = rawPath.substring("/topics/".length());
                int slashIdx = rest.indexOf('/');
                if (slashIdx >= 0) {
                    String rawTopic = rest.substring(0, slashIdx);
                    String action = rest.substring(slashIdx + 1);

                    if ("messages".equals(action)) {
                        if (!"POST".equalsIgnoreCase(method)) {
                            exchange.getResponseHeaders().set("Allow", "POST");
                            sendJsonError(exchange, 405, "Method " + method + " not allowed; use POST");
                            logger.logRequest(client, rawTopic, null, "405 Method Not Allowed (" + method + ")");
                            return;
                        }
                        handlePublish(exchange, client, rawTopic);
                        return;
                    }

                    if ("stream".equals(action)) {
                        if (!"GET".equalsIgnoreCase(method)) {
                            exchange.getResponseHeaders().set("Allow", "GET");
                            sendJsonError(exchange, 405, "Method " + method + " not allowed; use GET");
                            logger.logRequest(client, rawTopic, null, "405 Method Not Allowed (" + method + ")");
                            return;
                        }
                        handleSubscribe(exchange, client, rawTopic);
                        return;
                    }
                }
            }

            sendJsonError(exchange, 404, "Unknown endpoint: " + rawPath);
            logger.logRequest(client, "-", null, "404 Not Found (" + method + " " + rawPath + ")");
        } catch (Throwable t) {
            logger.logError("Unhandled error while processing HTTP request " + method + " " + rawPath, t);
            logger.logRequest(client, "-", null, "500 Internal Server Error");
            try {
                sendJsonError(exchange, 500, "Internal broker error");
            } catch (IOException ignored) {
                exchange.close();
            }
        }
    }

    private void handleListTopics(HttpExchange exchange, String client) throws IOException {
        Map<String, Long> topicSizes = brokerCore.listTopics();
        String json = BrokerMessage.GSON.toJson(topicSizes);
        sendJson(exchange, 200, json);
        logger.logRequest(client, "-", null, "200 OK (ListTopics: " + topicSizes.size() + " topics)");
    }

    private void handlePublish(HttpExchange exchange, String client, String rawTopic) throws IOException {
        String topic = decodeTopic(rawTopic);
        if (topic == null || !BrokerCore.isValidTopic(topic)) {
            sendJsonError(exchange, 400, "Invalid topic name; must match [A-Za-z0-9_-]+");
            logger.logRequest(client, rawTopic, null, "400 Bad Request (invalid topic)");
            return;
        }

        String authHeader = exchange.getRequestHeaders().getFirst("Authorization");
        TokenAuth.AuthLookup lookup = tokenAuth.authenticate(authHeader);
        if (lookup instanceof TokenAuth.AuthLookup.Invalid(String reason)) {
            exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
            sendJsonError(exchange, 401, "Unauthorized: " + reason);
            logger.logRequest(client, topic, null, "401 Unauthorized (" + reason + ")");
            return;
        }

        TokenAuth.TokenIdentity identity = ((TokenAuth.AuthLookup.Valid) lookup).identity();
        String clientLabel = tokenAuth.isEnabled()
                ? client + " [" + identity.publisher() + "]"
                : client;

        if (!tokenAuth.isTopicAllowed(identity, topic)) {
            sendJsonError(exchange, 403,
                    "Forbidden: publisher '" + identity.publisher() + "' cannot publish to topic '" + topic + "'");
            logger.logRequest(clientLabel, topic, null, "403 Forbidden (topic not allowed)");
            return;
        }

        String rawBody;
        try {
            rawBody = readBoundedBody(exchange.getRequestBody());
        } catch (BodyTooLargeException e) {
            sendJsonError(exchange, 400, "Request body exceeds maximum size of " + MAX_REQUEST_BODY_BYTES + " bytes");
            logger.logRequest(clientLabel, topic, null, "400 Bad Request (body too large)");
            return;
        }

        PublishPayload payload;
        try {
            payload = parsePublishPayload(rawBody);
        } catch (IllegalArgumentException e) {
            sendJsonError(exchange, 400, e.getMessage());
            logger.logRequest(clientLabel, topic, null, "400 Bad Request (" + e.getMessage() + ")");
            return;
        }

        BrokerMessage message = brokerCore.publish(topic, payload.sender(), payload.body());
        sendJson(exchange, 202, message.toJsonLine());
        logger.logRequest(clientLabel, topic, message.id(), "202 Accepted");
    }

    private void handleSubscribe(HttpExchange exchange, String client, String rawTopic) throws IOException {
        String topic = decodeTopic(rawTopic);
        if (topic == null || !BrokerCore.isValidTopic(topic)) {
            sendJsonError(exchange, 400, "Invalid topic name; must match [A-Za-z0-9_-]+");
            logger.logRequest(client, rawTopic, null, "400 Bad Request (invalid topic)");
            return;
        }

        String subId = brokerCore.nextSubscriberId();
        long afterId = brokerCore.getLastMessageId(topic);
        HttpSubscriber subscriber = new HttpSubscriber(subId, client, topic, afterId, exchange);

        try {
            // Hold the subscriber write lock across registration + sending headers so no message
            // can be written to the response stream before sendResponseHeaders(200, 0) completes,
            // and no message published right after the client sees 200 OK can be missed.
            subscriber.openStreamAndRegister(brokerCore);
            logger.logRequest(subId + " (" + client + ")", topic, null, "200 OK (subscribed)");
            subscriber.awaitClosed();
        } catch (IOException e) {
            logger.logRequest(subId + " (" + client + ")", topic, null,
                    "STREAM CLOSED (" + e.getMessage() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            brokerCore.unregisterSubscriber(subscriber);
            subscriber.close();
        }
    }

    private static String decodeTopic(String rawTopic) {
        if (rawTopic == null || rawTopic.isEmpty()) {
            return null;
        }
        try {
            return URLDecoder.decode(rawTopic, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String readBoundedBody(InputStream in) throws IOException, BodyTooLargeException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > MAX_REQUEST_BODY_BYTES) {
                throw new BodyTooLargeException();
            }
            out.write(buffer, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static PublishPayload parsePublishPayload(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            throw new IllegalArgumentException("Request body must be a JSON object with 'sender' and 'body'");
        }
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(rawBody);
        } catch (JsonSyntaxException e) {
            throw new IllegalArgumentException("Malformed JSON body");
        }
        if (!parsed.isJsonObject()) {
            throw new IllegalArgumentException("Request body must be a JSON object");
        }

        JsonObject obj = parsed.getAsJsonObject();
        String sender = extractRequiredString(obj, "sender");
        String body = extractRequiredString(obj, "body");
        return new PublishPayload(sender, body);
    }

    private static String extractRequiredString(JsonObject obj, String field) {
        JsonElement element = obj.get(field);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Field '" + field + "' is required and must be a non-empty string");
        }
        String value = element.getAsString();
        if (value.isBlank()) {
            throw new IllegalArgumentException("Field '" + field + "' must not be blank");
        }
        return value;
    }

    private static void sendJson(HttpExchange exchange, int statusCode, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", JSON_CONTENT_TYPE);
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        } finally {
            exchange.close();
        }
    }

    private static void sendJsonError(HttpExchange exchange, int statusCode, String message) throws IOException {
        JsonObject err = new JsonObject();
        err.addProperty("error", message);
        sendJson(exchange, statusCode, BrokerMessage.GSON.toJson(err));
    }

    private static String formatClientAddress(InetSocketAddress addr) {
        if (addr == null) {
            return "unknown";
        }
        return addr.getAddress().getHostAddress() + ":" + addr.getPort();
    }

    private record PublishPayload(String sender, String body) {}

    private static final class BodyTooLargeException extends Exception {}

    /**
     * Long-lived HTTP/1.1 chunked NDJSON subscriber stream.
     */
    private static final class HttpSubscriber implements Subscriber {
        private final String id;
        private final String clientInfo;
        private final String topic;
        private final long afterMessageId;
        private final HttpExchange exchange;
        private final OutputStream responseBody;
        private final Object writeLock = new Object();
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final CountDownLatch closedLatch = new CountDownLatch(1);

        HttpSubscriber(String id, String clientInfo, String topic, long afterMessageId, HttpExchange exchange) {
            this.id = id;
            this.clientInfo = clientInfo;
            this.topic = topic;
            this.afterMessageId = afterMessageId;
            this.exchange = exchange;
            this.responseBody = exchange.getResponseBody();
        }

        void openStreamAndRegister(BrokerCore brokerCore) throws IOException {
            synchronized (writeLock) {
                brokerCore.registerSubscriber(this);
                try {
                    exchange.getResponseHeaders().set("Content-Type", NDJSON_CONTENT_TYPE);
                    exchange.getResponseHeaders().set("Cache-Control", "no-cache");
                    // Chunked transfer encoding (responseLength == 0) + immediate flush so client sees 200 OK right away.
                    exchange.sendResponseHeaders(200, 0);
                    responseBody.flush();
                } catch (IOException e) {
                    brokerCore.unregisterSubscriber(this);
                    close();
                    throw e;
                }
            }
        }

        void awaitClosed() throws InterruptedException {
            closedLatch.await();
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public String clientInfo() {
            return clientInfo;
        }

        @Override
        public String topic() {
            return topic;
        }

        @Override
        public long afterMessageId() {
            return afterMessageId;
        }

        @Override
        public void deliver(BrokerMessage message) throws IOException {
            byte[] line = (message.toJsonLine() + "\n").getBytes(StandardCharsets.UTF_8);
            synchronized (writeLock) {
                if (closed.get()) {
                    throw new IOException("subscriber stream closed");
                }
                responseBody.write(line);
                responseBody.flush();
            }
        }

        @Override
        public boolean isClosed() {
            return closed.get();
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            synchronized (writeLock) {
                try {
                    responseBody.close();
                } catch (IOException ignored) {
                    // Client may already have disconnected
                } finally {
                    exchange.close();
                }
            }
            closedLatch.countDown();
        }
    }
}
