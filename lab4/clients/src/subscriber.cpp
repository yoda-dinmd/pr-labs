#include "common.h"
#include "http_transport.h"

#ifdef ENABLE_GRPC
#include "grpc_transport.h"
#endif

#include <atomic>
#include <iostream>
#include <string>
#include <string_view>

namespace {

std::atomic<bool> g_stop{false};

extern "C" void handle_signal(int /*sig*/) {
    g_stop.store(true);
}

void print_usage(std::string_view program) {
    std::cerr << "Usage: " << program << " [--grpc] <broker_address> <topic>\n";
}

} // namespace

int main(int argc, char* argv[]) {
    install_signal_handlers(handle_signal);

    bool use_grpc = false;
    int i = 1;
    if (argc > 1 && std::string_view{argv[1]} == "--grpc") {
        use_grpc = true;
        i = 2;
    }

    if (argc - i != 2) {
        print_usage(argv[0]);
        return 1;
    }

#ifndef ENABLE_GRPC
    if (use_grpc) {
        std::cerr << "Error: gRPC support is not built. Install grpc-devel protobuf-devel grpc-plugins and rebuild.\n";
        return 1;
    }
#endif

    const auto addr = parse_address(argv[i], use_grpc ? "50051" : "8080");
    if (!addr) {
        std::cerr << "Error: invalid broker address \"" << argv[i] << "\"\n";
        return 1;
    }

    const std::string topic = argv[i + 1];

    std::cerr << "Subscriber ready (" << (use_grpc ? "gRPC" : "HTTP") << ") -> "
              << addr->host_port() << ", topic=" << topic << '\n';

    bool ok = false;
    if (use_grpc) {
#ifdef ENABLE_GRPC
        ok = grpc_subscribe(*addr, topic, g_stop);
#endif
    } else {
        ok = http_subscribe(*addr, topic, g_stop);
    }

    return ok ? 0 : 1;
}
