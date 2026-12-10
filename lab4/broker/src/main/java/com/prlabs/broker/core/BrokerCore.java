package com.prlabs.broker.core;

import com.prlabs.broker.logging.BrokerLogger;
import com.prlabs.broker.model.BrokerMessage;
import com.prlabs.broker.storage.TopicStorage;

import java.io.IOException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Shared message broker engine used by both Part 1 (HTTP) and Part 2 (gRPC).
 *
 * Producer-consumer architecture:
 * - Publish requests are producers: they assign a sequential per-topic ID, persist atomically
 *   to disk, enqueue the message into deliveryQueue, and return immediately without waiting
 *   for subscriber delivery.
 * - A dedicated background delivery worker is the consumer: it dequeues messages in order and
 *   delivers each message to all active subscribers of that topic, dropping dead subscribers
 *   without affecting the rest.
 */
public final class BrokerCore {
    private static final Pattern VALID_TOPIC_PATTERN = Pattern.compile("^[A-Za-z0-9_-]+$");

    private final TopicStorage storage;
    private final BrokerLogger logger;
    private final ConcurrentHashMap<String, TopicState> topics = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<Subscriber>> subscribersByTopic = new ConcurrentHashMap<>();
    private final BlockingQueue<BrokerMessage> deliveryQueue = new LinkedBlockingQueue<>();
    private final AtomicLong subscriberIdSeq = new AtomicLong(0);
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final Thread deliveryThread;

    public BrokerCore(TopicStorage storage, BrokerLogger logger) throws IOException {
        this.storage = storage;
        this.logger = logger;

        Map<String, List<BrokerMessage>> persisted = storage.loadAllTopics();
        for (Map.Entry<String, List<BrokerMessage>> entry : persisted.entrySet()) {
            String topic = entry.getKey();
            List<BrokerMessage> msgs = entry.getValue();
            if (!msgs.isEmpty()) {
                topics.put(topic, new TopicState(topic, msgs));
            }
        }

        logger.logInfo("Loaded " + topics.size() + " persisted topic(s) from " + storage.getDataDir());

        this.deliveryThread = Thread.ofPlatform()
                .name("broker-delivery-worker")
                .daemon(false)
                .start(this::deliveryLoop);
    }

    public static boolean isValidTopic(String topic) {
        return topic != null && VALID_TOPIC_PATTERN.matcher(topic).matches();
    }

    public String nextSubscriberId() {
        return "sub-" + subscriberIdSeq.incrementAndGet();
    }

    /**
     * Assigns sequential ID + UTC timestamp, persists atomically, enqueues for background delivery,
     * and returns immediately.
     */
    public BrokerMessage publish(String topic, String sender, String body) throws IOException {
        TopicState state = topics.computeIfAbsent(topic, t -> new TopicState(t, List.of()));
        synchronized (state.lock()) {
            long id = state.lastIdUnsynchronized() + 1;
            Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
            BrokerMessage message = new BrokerMessage(id, topic, sender, body, now);

            List<BrokerMessage> updated = state.snapshotWithUnsynchronized(message);
            storage.saveTopic(topic, updated);

            state.appendUnsynchronized(message);
            // Enqueue inside the topic lock so messages for the same topic enter the queue in strict ID order.
            deliveryQueue.add(message);
            return message;
        }
    }

    /**
     * Returns the latest persisted message ID for a topic (0 if the topic has no messages yet).
     */
    public long getLastMessageId(String topic) {
        TopicState state = topics.get(topic);
        return state == null ? 0L : state.getLastId();
    }

    public void registerSubscriber(Subscriber subscriber) {
        subscribersByTopic
                .computeIfAbsent(subscriber.topic(), _ -> new CopyOnWriteArrayList<>())
                .add(subscriber);
    }

    public void unregisterSubscriber(Subscriber subscriber) {
        CopyOnWriteArrayList<Subscriber> list = subscribersByTopic.get(subscriber.topic());
        if (list != null) {
            list.remove(subscriber);
        }
    }

    /**
     * Returns a sorted map of existing topics to their total stored message counts.
     */
    public Map<String, Long> listTopics() {
        Map<String, Long> result = new TreeMap<>();
        for (Map.Entry<String, TopicState> entry : topics.entrySet()) {
            long count = entry.getValue().getMessageCount();
            if (count > 0) {
                result.put(entry.getKey(), count);
            }
        }
        return result;
    }

    private void deliveryLoop() {
        while (running.get()) {
            BrokerMessage message;
            try {
                message = deliveryQueue.take();
            } catch (InterruptedException e) {
                if (!running.get()) {
                    break;
                }
                continue;
            }
            deliverMessage(message);
        }
    }

    private void deliverMessage(BrokerMessage message) {
        CopyOnWriteArrayList<Subscriber> subscribers = subscribersByTopic.get(message.topic());
        if (subscribers == null || subscribers.isEmpty()) {
            return;
        }

        for (Subscriber sub : subscribers) {
            if (sub.isClosed()) {
                subscribers.remove(sub);
                continue;
            }
            if (message.id() <= sub.afterMessageId()) {
                continue;
            }
            String subLabel = sub.id() + " (" + sub.clientInfo() + ")";
            try {
                sub.deliver(message);
                logger.logDelivery(subLabel, message.topic(), message.id(), "OK");
            } catch (Exception e) {
                String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                logger.logDelivery(subLabel, message.topic(), message.id(),
                        "FAILED (" + reason + ") - subscriber removed");
                subscribers.remove(sub);
                sub.close();
            }
        }
    }

    public void shutdown() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        deliveryThread.interrupt();
        try {
            deliveryThread.join(2000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        for (CopyOnWriteArrayList<Subscriber> list : subscribersByTopic.values()) {
            for (Subscriber sub : list) {
                sub.close();
            }
            list.clear();
        }
    }
}
