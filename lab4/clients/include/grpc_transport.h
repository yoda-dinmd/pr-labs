#pragma once

#include "common.h"

#include <atomic>
#include <string_view>

// Sends one message via gRPC Broker.Publish.
// Returns false if the broker cannot be reached or disconnects.
[[nodiscard]] bool grpc_publish(
    const Address& addr,
    std::string_view topic,
    std::string_view sender,
    std::string_view body,
    std::string_view token);

// Subscribes via gRPC Broker.Subscribe and prints incoming messages.
// Returns true on Ctrl+C stop, false on broker disconnect or error.
[[nodiscard]] bool grpc_subscribe(
    const Address& addr,
    std::string_view topic,
    const std::atomic<bool>& stop);
