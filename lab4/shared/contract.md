# Lab 4 Integration Contract: Java Broker (Server) & C++ Clients (Publisher/Subscriber)

This document defines the strict boundaries and communication protocols between the Java Broker and the C++ Clients for **Laboratory Work 4: A Message Broker**. By adhering to this contract, both sides can be developed and tested in isolation and remain compatible with other students' brokers/clients.

---

## 1. Global Agreements

* **Encoding:** UTF-8 exclusively for all text and JSON.
* **Timestamps:** ISO-8601 UTC string format for Part 1 (e.g., `"2026-12-10T10:30:00Z"`). Part 2 uses `google.protobuf.Timestamp`.
* **Message IDs:** Strictly sequential per topic starting at `1` (`1, 2, 3, ...`), persisted across broker restarts.
* **Tokens (Task 3):** Simple opaque strings (e.g., `secret-token-123`).
* **Default Ports (suggested):**
  * Part 1 (HTTP): `8080` (e.g., `http://localhost:8080`)
  * Part 2 (gRPC): `50051` (e.g., `localhost:50051`, plaintext / insecure HTTP/2 for local & LAN testing)

### 1.1 Client CLI & Output Conventions (Both Parts)

* **Publisher CLI:**
  ```text
  publisher <broker_address> <topic> <sender> [token]
  ```
  Reads lines from `stdin` and publishes each non-empty line to `<topic>` as `<sender>`. The optional `[token]` is sent as `Authorization: Bearer <token>` (Part 1) or gRPC metadata `authorization: Bearer <token>` (Part 2) for Task 3.
* **Subscriber CLI:**
  ```text
  subscriber <broker_address> <topic>
  ```
  Prints each arriving message in order using the exact lab format:
  ```text
  [grades] teacher: Lab 3 grades are online
  ```
  Format: `[<topic>] <sender>: <body>`

---

## 2. Part 1: HTTP REST API Contract

* **Broker Constraint:** Built on Java's standard library `com.sun.net.httpserver.HttpServer` (no web frameworks).
* **Content Type:** All JSON requests and responses use `Content-Type: application/json; charset=utf-8` (stream responses use `application/x-ndjson; charset=utf-8` or `application/json; charset=utf-8`).
* **Topic Names:** URL path segment `{topic}` must be non-empty and contain no `/` characters (recommended pattern: `[A-Za-z0-9_-]+`).

### 2.1 Publish a Message

* **Endpoint:** `POST /topics/{topic}/messages`
* **Headers:**
  * `Content-Type: application/json`
  * `Authorization: Bearer <token>` *(required once Task 3 auth is enabled; optional/ignored in Task 1–2 if auth is disabled)*
* **Request Body (JSON):**
  ```json
  {
    "sender": "teacher",
    "body": "Lab 3 grades are online"
  }
  ```
  Both `sender` and `body` must be present and non-empty strings.
* **Success Response (`202 Accepted`):**
  The broker assigns `id` and `time`, persists/enqueues the message, and immediately returns the enriched message as JSON without waiting for subscriber delivery:
  ```json
  {
    "id": 1,
    "topic": "grades",
    "sender": "teacher",
    "body": "Lab 3 grades are online",
    "time": "2026-12-10T10:30:00Z"
  }
  ```

### 2.2 Subscribe to a Topic (Streaming)

* **Endpoint:** `GET /topics/{topic}/stream`
* **Required Header:** None (authentication is only required for publishing).
* **Semantics:**
  * Subscribing to a topic that has no messages yet is valid (`200 OK`) and waits for future messages.
  * Subscribers receive **only new messages** published after subscribing, delivered in ID order, once each.
* **Response Format (`200 OK`, Long-Lived HTTP/1.1 Stream):**
  * The Java broker calls `exchange.sendResponseHeaders(200, 0)` and **flushes immediately** (`exchange.getResponseBody().flush()`) so headers reach the client right away even before the first message arrives.
  * **Framing:** Newline-Delimited JSON (**NDJSON**). Every message MUST be serialized as **compact single-line JSON** (no pretty-printing, internal newlines escaped as `\n`), terminated by `\n`, and flushed immediately:
    ```json
    {"id":1,"topic":"grades","sender":"teacher","body":"Lab 3 grades are online","time":"2026-12-10T10:30:00Z"}
    {"id":2,"topic":"grades","sender":"Ana","body":"Can someone help with Lab 4?","time":"2026-12-10T10:35:12Z"}
    ```
  * **Important HTTP/1.1 Chunked Encoding Note for C++ Client:**
    Java's `HttpServer` automatically sends `Transfer-Encoding: chunked` whenever `sendResponseHeaders(200, 0)` is used on HTTP/1.1. The raw TCP wire bytes will therefore include chunk-size headers (`<hex-len>\r\n<chunk>\r\n`). Gabriel's C++ subscriber MUST either:
    1. Use an HTTP client that transparently decodes `Transfer-Encoding: chunked` (e.g., `libcurl`, `cpp-httplib`) before splitting lines by `\n`, **or**
    2. Decode HTTP/1.1 chunked framing itself on the raw socket before feeding decoded bytes into line-by-line JSON parsing (do **not** call `std::getline` directly on raw chunked socket bytes).

### 2.3 List Topics

* **Endpoint:** `GET /topics`
* **Required Header:** None.
* **Response (`200 OK`):**
  JSON object mapping each existing topic name to its total stored message count (`{}` if no topics exist yet):
  ```json
  {
    "grades": 2,
    "news": 15
  }
  ```

### 2.4 HTTP Error Responses & Edge Cases

All error responses return a JSON body of the form:
```json
{
  "error": "Human-readable error description"
}
```

1. **Missing or Unknown Token (`401 Unauthorized`):**
   * Broker returns `401 Unauthorized` with header `WWW-Authenticate: Bearer` and JSON error body.
2. **Valid Token, Disallowed Topic (`403 Forbidden`):**
   * Broker returns `403 Forbidden` with JSON error body.
3. **Malformed JSON / Missing Required Fields / Invalid Topic (`400 Bad Request`):**
   * Broker returns `400 Bad Request` with JSON error body.
4. **Unknown Endpoint (`404 Not Found`) / Unsupported HTTP Method (`405 Method Not Allowed`):**
   * Broker returns `404` or `405` with JSON error body.
5. **Subscriber Disconnects:**
   * If a subscriber closes the connection (`Ctrl+C`), writing/flushing to its `OutputStream` throws an `IOException`. The broker catches it, removes that subscriber from the topic's active subscriber list, logs the disconnect, and continues delivering to all remaining subscribers without crashing.

---

## 3. Part 2: gRPC Contract

In Part 2, the broker speaks **gRPC only** (no HTTP REST API). Both the Java server and C++ clients generate their stubs from `shared/broker.proto`.

* **Transport:** Plaintext HTTP/2 (`usePlaintext()` in Java, `grpc::InsecureChannelCredentials()` in C++).
* **Proto File:** See [`broker.proto`](./broker.proto).

### 3.1 gRPC Error Handling & Edge Cases

1. **Authentication (Task 3):**
   * The C++ publisher attaches metadata key `authorization` (lowercase, per HTTP/2 gRPC rules) with value `Bearer <token>`.
   * **Missing / Unknown Token:** Broker aborts with `UNAUTHENTICATED`.
   * **Valid Token, Disallowed Topic:** Broker aborts with `PERMISSION_DENIED`.
2. **Validation Errors:**
   * Empty `topic`, `sender`, or `body` in `PublishRequest`, or empty `topic` in `SubscribeRequest` -> `INVALID_ARGUMENT`.
3. **Streaming Disconnects (Java `grpc-java`):**
   * In `grpc-java`, cast the subscriber's `StreamObserver<Message>` to `ServerCallStreamObserver<Message>` and register `setOnCancelHandler(...)` to remove the subscriber cleanly when the client disconnects.
   * Also guard `onNext()` with `try/catch` and ensure calls to a subscriber's `StreamObserver` are synchronized (single background delivery thread or per-subscriber lock), since `StreamObserver` is not thread-safe.

---

## 4. Persistence, Auth Config & Restart Behavior (Tasks 2 & 3)

* **Persistence (Task 2):**
  * The broker persists messages on disk before acknowledging publishes (or atomically updates topic state) using **write-to-temp-file + atomic rename** (`Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)`).
  * On restart, the broker reloads stored messages/counts so no published message is lost and per-topic IDs continue from `lastId + 1`.
* **Token File Format (Task 3 - Broker Configuration):**
  The broker loads authorized publishers from a local config file (e.g., `tokens.json`) mapping tokens to publisher names and allowed topics:
  ```json
  {
    "teacher-token-123": {
      "publisher": "teacher",
      "topics": ["grades", "news"]
    },
    "ana-token-456": {
      "publisher": "Ana",
      "topics": ["news"]
    }
  }
  ```
* **Broker Logging:**
  Every incoming request and every delivery attempt is logged with: `timestamp`, `client`, `topic`, `messageId`, and `result`.
* **Client Disconnect Behavior:**
  If the broker stops or crashes, the C++ publisher and subscriber must detect EOF / socket closure / gRPC channel error, print a clean message (e.g., `Broker disconnected`), and exit cleanly without crashing.
