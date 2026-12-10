# Lab 4 C++ Publisher & Subscriber

Minimal C++ `publisher` and `subscriber` console programs supporting both **Part 1 (HTTP)** and **Part 2 (gRPC)** against the Java broker in `../broker`.

## Layout

```text
clients/
├── CMakeLists.txt
├── include/
│   ├── common.h           # Address parsing, "[topic] sender: body" formatting, signals
│   ├── http_transport.h   # Part 1 HTTP publish & chunked NDJSON subscribe
│   └── grpc_transport.h   # Part 2 gRPC publish & streaming subscribe
└── src/
    ├── http_transport.cpp
    ├── grpc_transport.cpp
    ├── publisher.cpp      # publisher [--grpc] <broker_address> <topic> <sender> [token]
    └── subscriber.cpp     # subscriber [--grpc] <broker_address> <topic>
```

## Build

```bash
cd lab4/clients
cmake -S . -B build
cmake --build build
```

`build/compile_commands.json` is generated automatically for `clangd`.

To enable `--grpc` (Part 2) on Fedora, install the gRPC/Protobuf dev packages and reconfigure:

```bash
sudo dnf install grpc-devel protobuf-devel grpc-plugins
cmake -S . -B build
cmake --build build
```

## Run

### Part 1: HTTP (default)

```bash
./build/subscriber http://localhost:8080 grades
./build/publisher http://localhost:8080 grades teacher
./build/publisher http://localhost:8080 grades teacher teacher-token-123
```

### Part 2: gRPC (`--grpc`)

```bash
./build/subscriber --grpc localhost:50051 grades
./build/publisher --grpc localhost:50051 grades teacher
./build/publisher --grpc localhost:50051 grades teacher teacher-token-123
```
