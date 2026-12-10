package com.prlabs.broker.core;

import com.prlabs.broker.model.BrokerMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * Per-topic state guarded by its own monitor lock so concurrent publishes to different topics
 * proceed in parallel while publishes to the same topic remain strictly sequential.
 */
final class TopicState {
    private final String name;
    private final Object lock = new Object();
    private final List<BrokerMessage> messages;
    private long lastId;

    TopicState(String name, List<BrokerMessage> initialMessages) {
        this.name = name;
        this.messages = new ArrayList<>(initialMessages);
        long maxId = 0;
        for (BrokerMessage msg : initialMessages) {
            if (msg.id() > maxId) {
                maxId = msg.id();
            }
        }
        this.lastId = maxId;
    }

    String name() {
        return name;
    }

    Object lock() {
        return lock;
    }

    long lastIdUnsynchronized() {
        return lastId;
    }

    List<BrokerMessage> snapshotWithUnsynchronized(BrokerMessage nextMessage) {
        List<BrokerMessage> copy = new ArrayList<>(messages.size() + 1);
        copy.addAll(messages);
        copy.add(nextMessage);
        return copy;
    }

    void appendUnsynchronized(BrokerMessage message) {
        messages.add(message);
        if (message.id() > lastId) {
            lastId = message.id();
        }
    }

    long getLastId() {
        synchronized (lock) {
            return lastId;
        }
    }

    long getMessageCount() {
        synchronized (lock) {
            return messages.size();
        }
    }
}
