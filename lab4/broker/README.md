# Lab 4 Java Message Broker

Java 25 implementation of the Laboratory Work 4 message broker covering both **Part 1 (HTTP REST + NDJSON streaming)** and **Part 2 (gRPC over plaintext HTTP/2)**, including **Task 1 (Publish & Deliver)**, **Task 2 (Crash-Safe Persistence & Restarts)**, and **Task 3 (Bearer Token Authentication & Authorization)**.

## Prerequisites

- **JDK 25** (`java -version`)
- **Apache Maven 3.9+** (`mvn -version`)

## Build

From the `broker/` directory:

```bash
mvn clean package
```

This generates the gRPC/Protobuf sources from `../shared/broker.proto`, compiles everything targeting Java 25 (`source=25`, `target=25`), and produces a runnable fat JAR at `target/message-broker-1.0-SNAPSHOT.jar`.

## Run

### Part 1: HTTP Broker (default port `8080`)

With authentication enabled (automatically loads `./tokens.json` if present):

```bash
java -jar target/message-broker-1.0-SNAPSHOT.jar --mode http --port 8080 --data-dir ./data --tokens ./tokens.json
```

Without authentication (Task 1 / Task 2 testing):

```bash
java -jar target/message-broker-1.0-SNAPSHOT.jar --mode http --port 8080 --data-dir ./data --no-auth
```

### Part 2: gRPC Broker (default port `50051`, no HTTP API)

With authentication enabled:

```bash
java -jar target/message-broker-1.0-SNAPSHOT.jar --mode grpc --port 50051 --data-dir ./data --tokens ./tokens.json
```

Without authentication:

```bash
java -jar target/message-broker-1.0-SNAPSHOT.jar --mode grpc --port 50051 --data-dir ./data --no-auth
```

## CLI Options

| Flag | Default | Description |
|---|---|---|
| `--mode <http\|grpc>` | `http` | Transport mode (`http` for Part 1, `grpc` for Part 2) |
| `--host <address>` | `0.0.0.0` | Network interface to bind to |
| `--port <port>` | `8080` / `50051` | Listen port |
| `--data-dir <path>` | `./data` | Directory where `<topic>.json` files are atomically persisted |
| `--tokens <path>` | `./tokens.json` (if exists) | JSON token file for Task 3 authentication |
| `--no-auth` | `false` | Disable Bearer token authentication |
| `--log-file <path>` | `<data-dir>/broker.log` | Append-only request & delivery log file |
| `--no-log-file` | `false` | Write logs to stdout only |
