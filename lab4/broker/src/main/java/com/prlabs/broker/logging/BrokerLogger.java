package com.prlabs.broker.logging;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * Thread-safe logger that records every incoming request and every delivery attempt
 * with timestamp, client, topic, message id, and result to both stdout and an optional log file.
 */
public final class BrokerLogger implements AutoCloseable {
    private final BufferedWriter fileWriter;
    private boolean closed = false;

    public BrokerLogger(Path logFile) throws IOException {
        if (logFile != null) {
            Path parent = logFile.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            this.fileWriter = Files.newBufferedWriter(
                    logFile,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
            );
        } else {
            this.fileWriter = null;
        }
    }

    public void logRequest(String client, String topic, Long messageId, String result) {
        writeLine(formatEvent("REQUEST", client, topic, messageId, result));
    }

    public void logDelivery(String client, String topic, long messageId, String result) {
        writeLine(formatEvent("DELIVERY", client, topic, messageId, result));
    }

    public void logInfo(String message) {
        String ts = Instant.now().truncatedTo(ChronoUnit.MILLIS).toString();
        writeLine(ts + " | INFO     | " + sanitize(message));
    }

    public void logError(String message, Throwable error) {
        String ts = Instant.now().truncatedTo(ChronoUnit.MILLIS).toString();
        String detail = error == null ? "" : " (" + error.getClass().getSimpleName() + ": " + error.getMessage() + ")";
        writeLine(ts + " | ERROR    | " + sanitize(message + detail));
    }

    private String formatEvent(String type, String client, String topic, Long messageId, String result) {
        String ts = Instant.now().truncatedTo(ChronoUnit.MILLIS).toString();
        String safeClient = (client == null || client.isBlank()) ? "-" : sanitize(client);
        String safeTopic = (topic == null || topic.isBlank()) ? "-" : sanitize(topic);
        String safeId = (messageId == null) ? "-" : Long.toString(messageId);
        String safeResult = (result == null || result.isBlank()) ? "-" : sanitize(result);
        return String.format("%s | %-8s | client=%s | topic=%s | msgId=%s | result=%s",
                ts, type, safeClient, safeTopic, safeId, safeResult);
    }

    private String sanitize(String value) {
        return value.replace('\r', ' ').replace('\n', ' ');
    }

    private synchronized void writeLine(String line) {
        System.out.println(line);
        if (fileWriter != null && !closed) {
            try {
                fileWriter.write(line);
                fileWriter.newLine();
                fileWriter.flush();
            } catch (IOException e) {
                System.err.println("Failed to write to broker log file: " + e.getMessage());
            }
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (fileWriter != null) {
            try {
                fileWriter.close();
            } catch (IOException ignored) {
                // Ignore errors during shutdown
            }
        }
    }
}
