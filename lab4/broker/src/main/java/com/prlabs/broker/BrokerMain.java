package com.prlabs.broker;

import com.prlabs.broker.auth.TokenAuth;
import com.prlabs.broker.core.BrokerCore;
import com.prlabs.broker.grpc.GrpcBrokerServer;
import com.prlabs.broker.http.HttpBrokerServer;
import com.prlabs.broker.logging.BrokerLogger;
import com.prlabs.broker.storage.TopicStorage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/**
 * Entry point for the Lab 4 Java Message Broker.
 *
 * Supports two mutually exclusive transport modes as required by the lab handout:
 * - Part 1 (--mode http): HTTP/1.1 REST + NDJSON streaming over Java's standard HttpServer (no gRPC).
 * - Part 2 (--mode grpc): gRPC over plaintext HTTP/2 (no HTTP REST API).
 */
public final class BrokerMain {
    private static final int DEFAULT_HTTP_PORT = 8080;
    private static final int DEFAULT_GRPC_PORT = 50051;

    public static void main(String[] args) {
        Config config;
        try {
            config = parseArgs(args);
        } catch (IllegalArgumentException e) {
            System.err.println("Error: " + e.getMessage());
            printUsage();
            System.exit(1);
            return;
        }

        if (config.showHelp) {
            printUsage();
            return;
        }

        Path logFile = config.noLogFile
                ? null
                : (config.logFile != null ? config.logFile : config.dataDir.resolve("broker.log"));

        try (BrokerLogger logger = new BrokerLogger(logFile)) {
            TokenAuth tokenAuth = loadTokenAuth(config, logger);
            TopicStorage storage = new TopicStorage(config.dataDir);
            BrokerCore brokerCore = new BrokerCore(storage, logger);

            if ("http".equals(config.mode)) {
                HttpBrokerServer httpServer = new HttpBrokerServer(
                        config.host, config.port, brokerCore, tokenAuth, logger);
                CountDownLatch shutdownLatch = new CountDownLatch(1);

                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    logger.logInfo("Shutting down HTTP broker...");
                    brokerCore.shutdown();
                    httpServer.stop();
                    shutdownLatch.countDown();
                }, "broker-shutdown"));

                httpServer.start();
                shutdownLatch.await();
            } else {
                GrpcBrokerServer grpcServer = new GrpcBrokerServer(
                        config.host, config.port, brokerCore, tokenAuth, logger);

                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    logger.logInfo("Shutting down gRPC broker...");
                    brokerCore.shutdown();
                    grpcServer.stop();
                }, "broker-shutdown"));

                grpcServer.start();
                grpcServer.blockUntilShutdown();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            System.err.println("Broker failed to start: " + e.getMessage());
            e.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static TokenAuth loadTokenAuth(Config config, BrokerLogger logger) throws Exception {
        if (config.noAuth) {
            logger.logInfo("Authentication disabled (--no-auth)");
            return TokenAuth.disabled();
        }
        if (config.tokensFile != null) {
            TokenAuth auth = TokenAuth.fromFile(config.tokensFile);
            logger.logInfo("Loaded " + auth.tokenCount() + " publisher token(s) from " + config.tokensFile.toAbsolutePath());
            return auth;
        }
        Path defaultTokens = Path.of("tokens.json");
        if (Files.isRegularFile(defaultTokens)) {
            TokenAuth auth = TokenAuth.fromFile(defaultTokens);
            logger.logInfo("Loaded " + auth.tokenCount() + " publisher token(s) from " + defaultTokens.toAbsolutePath());
            return auth;
        }
        logger.logInfo("No tokens.json found and --tokens not provided; authentication disabled");
        return TokenAuth.disabled();
    }

    private static Config parseArgs(String[] args) {
        Config config = new Config();
        Integer explicitPort = null;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "-h", "--help" -> config.showHelp = true;
                case "--mode" -> {
                    String value = requireValue(args, ++i, "--mode").toLowerCase();
                    if (!"http".equals(value) && !"grpc".equals(value)) {
                        throw new IllegalArgumentException("Invalid --mode '" + value + "' (expected 'http' or 'grpc')");
                    }
                    config.mode = value;
                }
                case "--host" -> config.host = requireValue(args, ++i, "--host");
                case "--port" -> {
                    String value = requireValue(args, ++i, "--port");
                    try {
                        explicitPort = Integer.parseInt(value);
                        if (explicitPort < 1 || explicitPort > 65535) {
                            throw new IllegalArgumentException("Port out of range: " + explicitPort);
                        }
                    } catch (NumberFormatException e) {
                        throw new IllegalArgumentException("Invalid port number: " + value);
                    }
                }
                case "--data-dir" -> config.dataDir = Path.of(requireValue(args, ++i, "--data-dir"));
                case "--tokens" -> config.tokensFile = Path.of(requireValue(args, ++i, "--tokens"));
                case "--no-auth" -> config.noAuth = true;
                case "--log-file" -> config.logFile = Path.of(requireValue(args, ++i, "--log-file"));
                case "--no-log-file" -> config.noLogFile = true;
                default -> throw new IllegalArgumentException("Unknown argument: " + arg);
            }
        }

        if (config.noAuth && config.tokensFile != null) {
            throw new IllegalArgumentException("Cannot combine --no-auth with --tokens");
        }

        config.port = (explicitPort != null)
                ? explicitPort
                : ("grpc".equals(config.mode) ? DEFAULT_GRPC_PORT : DEFAULT_HTTP_PORT);
        return config;
    }

    private static String requireValue(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[index];
    }

    private static void printUsage() {
        System.out.println("""
                Lab 4 Java Message Broker (Java 25)
                Usage:
                  java -jar target/message-broker-1.0-SNAPSHOT.jar [options]

                Options:
                  --mode <http|grpc>   Transport mode: 'http' (Part 1, default) or 'grpc' (Part 2)
                  --host <address>     Bind address (default: 0.0.0.0)
                  --port <port>        Listen port (default: 8080 for http, 50051 for grpc)
                  --data-dir <path>    Directory for persisted topic files (default: ./data)
                  --tokens <path>      JSON token file for Task 3 auth (auto-loads ./tokens.json if present)
                  --no-auth            Disable Bearer token authentication (for Task 1/2 testing)
                  --log-file <path>    Path to append broker log lines (default: <data-dir>/broker.log)
                  --no-log-file        Log to stdout only
                  -h, --help           Show this help message
                """);
    }

    private static final class Config {
        boolean showHelp = false;
        String mode = "http";
        String host = "0.0.0.0";
        int port = DEFAULT_HTTP_PORT;
        Path dataDir = Path.of("data");
        Path tokensFile = null;
        boolean noAuth = false;
        Path logFile = null;
        boolean noLogFile = false;
    }
}

