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
    std::cerr << "Usage: " << program
              << " [--grpc] <broker_address> <topic> <sender> [token]\n";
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

    const int remaining = argc - i;
    if (remaining < 3 || remaining > 4) {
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
    const std::string sender = argv[i + 2];
    const std::string token = (remaining == 4) ? argv[i + 3] : "";

    std::cerr << "Publisher ready (" << (use_grpc ? "gRPC" : "HTTP") << ") -> "
              << addr->host_port() << ", topic=" << topic << ", sender=" << sender << '\n';

    std::string line;
    while (!g_stop.load() && std::getline(std::cin, line)) {
        if (!line.empty() && line.back() == '\r') {
            line.pop_back();
        }
        if (is_blank(line)) {
            continue;
        }

        bool ok = false;
        if (use_grpc) {
#ifdef ENABLE_GRPC
            ok = grpc_publish(*addr, topic, sender, line, token);
#endif
        } else {
            ok = http_publish(*addr, topic, sender, line, token);
        }

        if (!ok) {
            return 1;
        }
    }

    return 0;
}
