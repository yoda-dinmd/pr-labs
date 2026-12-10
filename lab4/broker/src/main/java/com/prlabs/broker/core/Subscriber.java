package com.prlabs.broker.core;

import com.prlabs.broker.model.BrokerMessage;

import java.io.IOException;

/**
 * Transport-agnostic representation of a connected topic subscriber (HTTP stream or gRPC stream).
 */
public interface Subscriber {
    String id();

    String clientInfo();

    String topic();

    /**
     * Last message ID that existed in this topic at the moment the subscriber registered.
     * Only messages with id > afterMessageId() are delivered to this subscriber.
     */
    long afterMessageId();

    void deliver(BrokerMessage message) throws IOException;

    boolean isClosed();

    void close();
}
