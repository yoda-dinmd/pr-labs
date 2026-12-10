package com.prlabs.broker.grpc;

import broker.grpc.BrokerGrpc;
import broker.grpc.ListTopicsReply;
import broker.grpc.ListTopicsRequest;
import broker.grpc.Message;
import broker.grpc.PublishReply;
import broker.grpc.PublishRequest;
import broker.grpc.SubscribeRequest;
import com.google.protobuf.Timestamp;
import com.prlabs.broker.auth.TokenAuth;
import com.prlabs.broker.core.BrokerCore;
import com.prlabs.broker.core.Subscriber;
import com.prlabs.broker.logging.BrokerLogger;
import com.prlabs.broker.model.BrokerMessage;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Part 2 gRPC Message Broker (plaintext HTTP/2, no HTTP REST API).
 * Implements the service defined in shared/broker.proto.
 */
public final class GrpcBrokerServer {
    static {
        // Prevent shaded Netty from probing deprecated sun.misc.Unsafe on Java 25 unless overridden.
        if (System.getProperty("io.grpc.netty.shaded.io.netty.noUnsafe") == null) {
            System.setProperty("io.grpc.netty.shaded.io.netty.noUnsafe", "true");
        }
    }

    private static final Metadata.Key<String> AUTHORIZATION_METADATA_KEY =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
    private static final Context.Key<String> AUTH_HEADER_CONTEXT_KEY =
            Context.key("authorization");
    private static final Context.Key<String> CLIENT_ADDR_CONTEXT_KEY =
            Context.key("clientAddress");

    private final String host;
    private final int port;
    private final BrokerCore brokerCore;
    private final TokenAuth tokenAuth;
    private final BrokerLogger logger;
    private final Server server;

    public GrpcBrokerServer(
            String host,
            int port,
            BrokerCore brokerCore,
            TokenAuth tokenAuth,
            BrokerLogger logger
    ) {
        this.host = host;
        this.port = port;
        this.brokerCore = brokerCore;
        this.tokenAuth = tokenAuth;
        this.logger = logger;
        this.server = NettyServerBuilder.forAddress(new InetSocketAddress(host, port))
                .addService(new BrokerGrpcService())
                .intercept(new RequestMetadataInterceptor())
                .build();
    }

    public void start() throws IOException {
        server.start();
        logger.logInfo("gRPC broker listening on " + host + ":" + port
                + " (plaintext HTTP/2, auth=" + (tokenAuth.isEnabled() ? "enabled" : "disabled") + ")");
    }

    public void blockUntilShutdown() throws InterruptedException {
        server.awaitTermination();
    }

    public void stop() {
        server.shutdown();
        try {
            if (!server.awaitTermination(3, TimeUnit.SECONDS)) {
                server.shutdownNow();
            }
        } catch (InterruptedException e) {
            server.shutdownNow();
            Thread.currentThread().interrupt();
        }
        logger.logInfo("gRPC broker stopped");
    }

    /**
     * Captures the lowercase `authorization` gRPC metadata header and peer IP/port into gRPC Context.
     */
    private static final class RequestMetadataInterceptor implements ServerInterceptor {
        @Override
        public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
                ServerCall<ReqT, RespT> call,
                Metadata headers,
                ServerCallHandler<ReqT, RespT> next
        ) {
            String authHeader = headers.get(AUTHORIZATION_METADATA_KEY);
            SocketAddress remote = call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR);
            String clientAddr = formatRemoteAddress(remote);

            Context ctx = Context.current()
                    .withValue(AUTH_HEADER_CONTEXT_KEY, authHeader)
                    .withValue(CLIENT_ADDR_CONTEXT_KEY, clientAddr);
            return Contexts.interceptCall(ctx, call, headers, next);
        }

        private static String formatRemoteAddress(SocketAddress remote) {
            if (remote instanceof InetSocketAddress inet) {
                return inet.getAddress().getHostAddress() + ":" + inet.getPort();
            }
            return remote == null ? "unknown" : remote.toString();
        }
    }

    private final class BrokerGrpcService extends BrokerGrpc.BrokerImplBase {
        @Override
        public void publish(PublishRequest request, StreamObserver<PublishReply> responseObserver) {
            String client = CLIENT_ADDR_CONTEXT_KEY.get();
            String topic = request.getTopic();

            try {
                // 1. Authenticate Bearer token (Task 3)
                String authHeader = AUTH_HEADER_CONTEXT_KEY.get();
                TokenAuth.AuthLookup lookup = tokenAuth.authenticate(authHeader);
                if (lookup instanceof TokenAuth.AuthLookup.Invalid(String reason)) {
                    logger.logRequest(client, topic, null, "UNAUTHENTICATED (" + reason + ")");
                    responseObserver.onError(Status.UNAUTHENTICATED.withDescription(reason).asRuntimeException());
                    return;
                }

                TokenAuth.TokenIdentity identity = ((TokenAuth.AuthLookup.Valid) lookup).identity();
                String clientLabel = tokenAuth.isEnabled()
                        ? client + " [" + identity.publisher() + "]"
                        : client;

                // 2. Validate topic name
                if (!BrokerCore.isValidTopic(topic)) {
                    String msg = "Invalid or empty topic name; must match [A-Za-z0-9_-]+";
                    logger.logRequest(clientLabel, topic, null, "INVALID_ARGUMENT (invalid topic)");
                    responseObserver.onError(Status.INVALID_ARGUMENT.withDescription(msg).asRuntimeException());
                    return;
                }

                // 3. Check topic publish permission (Task 3)
                if (!tokenAuth.isTopicAllowed(identity, topic)) {
                    String msg = "Publisher '" + identity.publisher()
                            + "' is not allowed to publish to topic '" + topic + "'";
                    logger.logRequest(clientLabel, topic, null, "PERMISSION_DENIED (topic not allowed)");
                    responseObserver.onError(Status.PERMISSION_DENIED.withDescription(msg).asRuntimeException());
                    return;
                }

                // 4. Validate sender and body
                String sender = request.getSender();
                String body = request.getBody();
                if (sender == null || sender.isBlank()) {
                    logger.logRequest(clientLabel, topic, null, "INVALID_ARGUMENT (empty sender)");
                    responseObserver.onError(Status.INVALID_ARGUMENT
                            .withDescription("Field 'sender' must not be empty").asRuntimeException());
                    return;
                }
                if (body == null || body.isBlank()) {
                    logger.logRequest(clientLabel, topic, null, "INVALID_ARGUMENT (empty body)");
                    responseObserver.onError(Status.INVALID_ARGUMENT
                            .withDescription("Field 'body' must not be empty").asRuntimeException());
                    return;
                }

                // 5. Persist + enqueue and respond immediately
                BrokerMessage message = brokerCore.publish(topic, sender, body);
                PublishReply reply = PublishReply.newBuilder()
                        .setId(message.id())
                        .setTime(toProtoTimestamp(message.time()))
                        .build();

                logger.logRequest(clientLabel, topic, message.id(), "OK (Publish)");
                responseObserver.onNext(reply);
                responseObserver.onCompleted();
            } catch (Throwable t) {
                logger.logError("Unhandled error in gRPC Publish", t);
                logger.logRequest(client, topic, null, "INTERNAL (" + t.getMessage() + ")");
                responseObserver.onError(Status.INTERNAL
                        .withDescription("Internal broker error").asRuntimeException());
            }
        }

        @Override
        public void subscribe(SubscribeRequest request, StreamObserver<Message> responseObserver) {
            String client = CLIENT_ADDR_CONTEXT_KEY.get();
            String topic = request.getTopic();

            try {
                if (!BrokerCore.isValidTopic(topic)) {
                    String msg = "Invalid or empty topic name; must match [A-Za-z0-9_-]+";
                    logger.logRequest(client, topic, null, "INVALID_ARGUMENT (invalid topic)");
                    responseObserver.onError(Status.INVALID_ARGUMENT.withDescription(msg).asRuntimeException());
                    return;
                }

                ServerCallStreamObserver<Message> serverObserver =
                        (ServerCallStreamObserver<Message>) responseObserver;

                String subId = brokerCore.nextSubscriberId();
                long afterId = brokerCore.getLastMessageId(topic);
                GrpcSubscriber subscriber = new GrpcSubscriber(subId, client, topic, afterId, serverObserver);

                serverObserver.setOnCancelHandler(() -> {
                    brokerCore.unregisterSubscriber(subscriber);
                    subscriber.markCancelled();
                    logger.logRequest(subId + " (" + client + ")", topic, null, "CANCELLED (subscriber disconnected)");
                });

                brokerCore.registerSubscriber(subscriber);
                logger.logRequest(subId + " (" + client + ")", topic, null, "OK (Subscribe)");
            } catch (Throwable t) {
                logger.logError("Unhandled error in gRPC Subscribe", t);
                logger.logRequest(client, topic, null, "INTERNAL (" + t.getMessage() + ")");
                responseObserver.onError(Status.INTERNAL
                        .withDescription("Internal broker error").asRuntimeException());
            }
        }

        @Override
        public void listTopics(ListTopicsRequest request, StreamObserver<ListTopicsReply> responseObserver) {
            String client = CLIENT_ADDR_CONTEXT_KEY.get();
            try {
                Map<String, Long> topicCounts = brokerCore.listTopics();
                ListTopicsReply reply = ListTopicsReply.newBuilder()
                        .putAllTopics(topicCounts)
                        .build();
                logger.logRequest(client, "-", null, "OK (ListTopics: " + topicCounts.size() + " topics)");
                responseObserver.onNext(reply);
                responseObserver.onCompleted();
            } catch (Throwable t) {
                logger.logError("Unhandled error in gRPC ListTopics", t);
                logger.logRequest(client, "-", null, "INTERNAL (" + t.getMessage() + ")");
                responseObserver.onError(Status.INTERNAL
                        .withDescription("Internal broker error").asRuntimeException());
            }
        }
    }

    /**
     * Thread-safe wrapper around a gRPC {@link ServerCallStreamObserver}.
     */
    private static final class GrpcSubscriber implements Subscriber {
        private final String id;
        private final String clientInfo;
        private final String topic;
        private final long afterMessageId;
        private final ServerCallStreamObserver<Message> observer;
        private final Object streamLock = new Object();
        private final AtomicBoolean closed = new AtomicBoolean(false);

        GrpcSubscriber(
                String id,
                String clientInfo,
                String topic,
                long afterMessageId,
                ServerCallStreamObserver<Message> observer
        ) {
            this.id = id;
            this.clientInfo = clientInfo;
            this.topic = topic;
            this.afterMessageId = afterMessageId;
            this.observer = observer;
        }

        void markCancelled() {
            closed.set(true);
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
            Message proto = toProtoMessage(message);
            synchronized (streamLock) {
                if (closed.get() || observer.isCancelled()) {
                    closed.set(true);
                    throw new IOException("gRPC stream cancelled");
                }
                try {
                    observer.onNext(proto);
                } catch (RuntimeException e) {
                    closed.set(true);
                    throw new IOException("gRPC onNext failed: " + e.getMessage(), e);
                }
            }
        }

        @Override
        public boolean isClosed() {
            return closed.get() || observer.isCancelled();
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            synchronized (streamLock) {
                if (!observer.isCancelled()) {
                    try {
                        observer.onCompleted();
                    } catch (RuntimeException ignored) {
                        // Stream may already be terminated
                    }
                }
            }
        }
    }

    private static Timestamp toProtoTimestamp(Instant instant) {
        return Timestamp.newBuilder()
                .setSeconds(instant.getEpochSecond())
                .setNanos(instant.getNano())
                .build();
    }

    private static Message toProtoMessage(BrokerMessage message) {
        return Message.newBuilder()
                .setId(message.id())
                .setTopic(message.topic())
                .setSender(message.sender())
                .setBody(message.body())
                .setTime(toProtoTimestamp(message.time()))
                .build();
    }
}
