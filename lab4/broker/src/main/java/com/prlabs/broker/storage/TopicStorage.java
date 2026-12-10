package com.prlabs.broker.storage;

import com.google.gson.JsonSyntaxException;
import com.google.gson.reflect.TypeToken;
import com.prlabs.broker.model.BrokerMessage;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Crash-safe disk persistence for topic messages (Task 2: Restarts).
 * Each topic is stored in its own JSON file inside dataDir.
 * Every update is written to a temporary file, fsynced to disk, and atomically moved into place.
 */
public final class TopicStorage {
    private static final String JSON_SUFFIX = ".json";
    private static final String TMP_SUFFIX = ".tmp";
    private static final Type MESSAGE_LIST_TYPE = new TypeToken<List<BrokerMessage>>() {}.getType();

    private final Path dataDir;

    public TopicStorage(Path dataDir) throws IOException {
        this.dataDir = dataDir.toAbsolutePath().normalize();
        Files.createDirectories(this.dataDir);
    }

    public Path getDataDir() {
        return dataDir;
    }

    /**
     * Loads all persisted topics from disk and cleans up any leftover temporary files
     * from an interrupted write before a crash.
     */
    public Map<String, List<BrokerMessage>> loadAllTopics() throws IOException {
        Map<String, List<BrokerMessage>> loaded = new HashMap<>();

        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dataDir)) {
            for (Path file : stream) {
                if (!Files.isRegularFile(file)) {
                    continue;
                }
                String fileName = file.getFileName().toString();
                if (fileName.endsWith(TMP_SUFFIX)) {
                    // Stale temporary file left behind by a killed write; safe to delete
                    Files.deleteIfExists(file);
                    continue;
                }
                if (!fileName.endsWith(JSON_SUFFIX)) {
                    continue;
                }
                String topic = fileName.substring(0, fileName.length() - JSON_SUFFIX.length());
                if (topic.isEmpty()) {
                    continue;
                }
                String content = Files.readString(file, StandardCharsets.UTF_8);
                List<BrokerMessage> messages;
                try {
                    messages = BrokerMessage.GSON.fromJson(content, MESSAGE_LIST_TYPE);
                } catch (JsonSyntaxException e) {
                    throw new IOException("Corrupted topic file " + file + ": " + e.getMessage(), e);
                }
                if (messages == null) {
                    messages = new ArrayList<>();
                } else {
                    messages = new ArrayList<>(messages);
                    messages.sort(Comparator.comparingLong(BrokerMessage::id));
                }
                loaded.put(topic, messages);
            }
        }

        return loaded;
    }

    /**
     * Atomically saves the full message list for a topic using write-to-temp + fsync + atomic move.
     * Caller must hold the topic's lock so concurrent writes to the same topic never collide.
     */
    public void saveTopic(String topic, List<BrokerMessage> messages) throws IOException {
        Path targetFile = dataDir.resolve(topic + JSON_SUFFIX);
        Path tempFile = dataDir.resolve(topic + JSON_SUFFIX + TMP_SUFFIX);

        byte[] payload = BrokerMessage.GSON.toJson(messages, MESSAGE_LIST_TYPE)
                .getBytes(StandardCharsets.UTF_8);

        try (FileChannel channel = FileChannel.open(
                tempFile,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buffer = ByteBuffer.wrap(payload);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }

        try {
            Files.move(tempFile, targetFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tempFile, targetFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
