#pragma once

#include <cctype>
#include <csignal>
#include <iostream>
#include <optional>
#include <string>
#include <string_view>

struct Address {
    std::string host;
    std::string port;

    [[nodiscard]] std::string host_port() const {
        return host + ":" + port;
    }
};

// Parses "http://host:port", "host:port", or "host" (falls back to default_port).
[[nodiscard]] inline std::optional<Address> parse_address(
    std::string_view raw,
    std::string_view default_port) {
    if (raw.rfind("http://", 0) == 0) {
        raw.remove_prefix(7);
    }
    if (!raw.empty() && raw.back() == '/') {
        raw.remove_suffix(1);
    }
    if (raw.empty() || raw.find('/') != std::string_view::npos) {
        return std::nullopt;
    }

    const std::size_t colon = raw.find(':');
    if (colon == std::string_view::npos) {
        return Address{std::string{raw}, std::string{default_port}};
    }

    const std::string_view host = raw.substr(0, colon);
    const std::string_view port = raw.substr(colon + 1);
    if (host.empty() || port.empty()) {
        return std::nullopt;
    }
    return Address{std::string{host}, std::string{port}};
}

inline void print_message(
    std::string_view topic,
    std::string_view sender,
    std::string_view body) {
    std::cout << '[' << topic << "] " << sender << ": " << body << std::endl;
}

[[nodiscard]] inline bool is_blank(std::string_view text) noexcept {
    for (char ch : text) {
        if (std::isspace(static_cast<unsigned char>(ch)) == 0) {
            return false;
        }
    }
    return true;
}

inline void install_signal_handlers(void (*handler)(int)) {
    std::signal(SIGPIPE, SIG_IGN);

    struct sigaction sa{};
    sa.sa_handler = handler;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = 0; // Interrupt blocking I/O on Ctrl+C instead of restarting.
    sigaction(SIGINT, &sa, nullptr);
    sigaction(SIGTERM, &sa, nullptr);
}
