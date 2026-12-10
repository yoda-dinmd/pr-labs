#include "http_transport.h"

#include <nlohmann/json.hpp>

#include <netdb.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <unistd.h>

#include <cctype>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <iostream>
#include <string>

namespace {

constexpr int kTimeoutSeconds = 5;

void set_recv_timeout(int sock, int seconds) {
    timeval tv{};
    tv.tv_sec = static_cast<time_t>(seconds);
    (void)::setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
}

int connect_tcp(const Address& addr) {
    addrinfo hints{};
    hints.ai_family = AF_UNSPEC;
    hints.ai_socktype = SOCK_STREAM;

    addrinfo* res = nullptr;
    if (::getaddrinfo(addr.host.c_str(), addr.port.c_str(), &hints, &res) != 0) {
        return -1;
    }

    int sock = -1;
    for (addrinfo* p = res; p != nullptr; p = p->ai_next) {
        sock = ::socket(p->ai_family, p->ai_socktype, p->ai_protocol);
        if (sock < 0) {
            continue;
        }
        timeval tv{};
        tv.tv_sec = static_cast<time_t>(kTimeoutSeconds);
        (void)::setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
        (void)::setsockopt(sock, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

        if (::connect(sock, p->ai_addr, p->ai_addrlen) == 0) {
            break;
        }
        ::close(sock);
        sock = -1;
    }

    ::freeaddrinfo(res);
    return sock;
}

bool send_all(int sock, std::string_view data) {
    std::size_t sent = 0;
    while (sent < data.size()) {
        const ssize_t n = ::send(sock, data.data() + sent, data.size() - sent, MSG_NOSIGNAL);
        if (n <= 0) {
            return false;
        }
        sent += static_cast<std::size_t>(n);
    }
    return true;
}

bool read_line(FILE* fp, std::string& out) {
    out.clear();
    char buf[1024];
    while (std::fgets(buf, sizeof(buf), fp) != nullptr) {
        out += buf;
        if (!out.empty() && out.back() == '\n') {
            out.pop_back();
            if (!out.empty() && out.back() == '\r') {
                out.pop_back();
            }
            return true;
        }
    }
    return !out.empty();
}

bool contains_case_insensitive(std::string_view haystack, std::string_view needle) {
    std::string lower;
    lower.reserve(haystack.size());
    for (char ch : haystack) {
        lower.push_back(static_cast<char>(std::tolower(static_cast<unsigned char>(ch))));
    }
    return lower.find(needle) != std::string::npos;
}

bool read_http_headers(FILE* fp, int& status_code, bool& chunked, long& content_length) {
    std::string line;
    if (!read_line(fp, line) || std::sscanf(line.c_str(), "HTTP/%*s %d", &status_code) != 1) {
        return false;
    }

    chunked = false;
    content_length = -1;
    while (read_line(fp, line) && !line.empty()) {
        if (contains_case_insensitive(line, "transfer-encoding:") &&
            contains_case_insensitive(line, "chunked")) {
            chunked = true;
        } else if (contains_case_insensitive(line, "content-length:")) {
            const std::size_t colon = line.find(':');
            if (colon != std::string::npos) {
                content_length = std::strtol(line.c_str() + colon + 1, nullptr, 10);
            }
        }
    }
    return true;
}

std::string read_http_body(FILE* fp, bool chunked, long content_length) {
    std::string body;
    if (chunked) {
        std::string size_line;
        while (read_line(fp, size_line)) {
            const std::size_t len = std::strtoul(size_line.c_str(), nullptr, 16);
            if (len == 0) {
                break;
            }
            std::string chunk(len, '\0');
            if (std::fread(chunk.data(), 1, len, fp) != len) {
                break;
            }
            body += chunk;
            std::string crlf;
            (void)read_line(fp, crlf);
        }
        return body;
    }

    if (content_length >= 0) {
        body.resize(static_cast<std::size_t>(content_length));
        const std::size_t got = std::fread(body.data(), 1, body.size(), fp);
        body.resize(got);
        return body;
    }

    char buf[4096];
    std::size_t n = 0;
    while ((n = std::fread(buf, 1, sizeof(buf), fp)) > 0) {
        body.append(buf, n);
    }
    return body;
}

std::string extract_error(std::string_view body) {
    const auto json = nlohmann::json::parse(body, nullptr, false);
    if (!json.is_discarded() && json.is_object() && json.contains("error") && json["error"].is_string()) {
        return json["error"].get<std::string>();
    }
    return std::string{body};
}

void handle_ndjson_line(std::string_view line) {
    if (is_blank(line)) {
        return;
    }
    const auto json = nlohmann::json::parse(line, nullptr, false);
    if (json.is_discarded() || !json.contains("topic") || !json.contains("sender") || !json.contains("body")) {
        return;
    }
    print_message(
        json["topic"].get<std::string>(),
        json["sender"].get<std::string>(),
        json["body"].get<std::string>());
}

void flush_lines(std::string& buffer) {
    std::size_t pos = buffer.find('\n');
    while (pos != std::string::npos) {
        std::string_view line{buffer.data(), pos};
        if (!line.empty() && line.back() == '\r') {
            line.remove_suffix(1);
        }
        handle_ndjson_line(line);
        buffer.erase(0, pos + 1);
        pos = buffer.find('\n');
    }
}

} // namespace

bool http_publish(
    const Address& addr,
    std::string_view topic,
    std::string_view sender,
    std::string_view body,
    std::string_view token) {
    const int sock = connect_tcp(addr);
    if (sock < 0) {
        std::cerr << "Broker disconnected\n";
        return false;
    }

    const std::string json_body = nlohmann::json{{"sender", sender}, {"body", body}}.dump();
    std::string req =
        "POST /topics/" + std::string{topic} + "/messages HTTP/1.1\r\n"
        "Host: " + addr.host_port() + "\r\n"
        "Content-Type: application/json\r\n"
        "Content-Length: " + std::to_string(json_body.size()) + "\r\n";
    if (!token.empty()) {
        req += "Authorization: Bearer " + std::string{token} + "\r\n";
    }
    req += "Connection: close\r\n\r\n" + json_body;

    if (!send_all(sock, req)) {
        ::close(sock);
        std::cerr << "Broker disconnected\n";
        return false;
    }

    FILE* fp = ::fdopen(sock, "r");
    if (fp == nullptr) {
        ::close(sock);
        std::cerr << "Broker disconnected\n";
        return false;
    }

    int status = 0;
    bool chunked = false;
    long content_length = -1;
    if (!read_http_headers(fp, status, chunked, content_length)) {
        std::fclose(fp);
        std::cerr << "Broker disconnected\n";
        return false;
    }

    const std::string resp_body = read_http_body(fp, chunked, content_length);
    std::fclose(fp);

    if (status == 202 || status == 200) {
        const auto json = nlohmann::json::parse(resp_body, nullptr, false);
        if (!json.is_discarded() && json.contains("id") && json["id"].is_number_integer()) {
            std::cout << "[published] id=" << json["id"].get<std::int64_t>() << '\n';
        } else {
            std::cout << "[published]\n";
        }
        return true;
    }

    std::cerr << "[error " << status << "] " << extract_error(resp_body) << '\n';
    return true;
}

bool http_subscribe(
    const Address& addr,
    std::string_view topic,
    const std::atomic<bool>& stop) {
    const int sock = connect_tcp(addr);
    if (sock < 0) {
        std::cerr << "Broker disconnected\n";
        return false;
    }

    const std::string req =
        "GET /topics/" + std::string{topic} + "/stream HTTP/1.1\r\n"
        "Host: " + addr.host_port() + "\r\n"
        "Connection: close\r\n\r\n";

    if (!send_all(sock, req)) {
        ::close(sock);
        std::cerr << "Broker disconnected\n";
        return false;
    }

    FILE* fp = ::fdopen(sock, "r");
    if (fp == nullptr) {
        ::close(sock);
        std::cerr << "Broker disconnected\n";
        return false;
    }

    int status = 0;
    bool chunked = false;
    long content_length = -1;
    if (!read_http_headers(fp, status, chunked, content_length)) {
        std::fclose(fp);
        std::cerr << (stop.load() ? "Subscriber stopped.\n" : "Broker disconnected\n");
        return stop.load();
    }

    if (status != 200) {
        const std::string err_body = read_http_body(fp, chunked, content_length);
        std::fclose(fp);
        std::cerr << "[error " << status << "] " << extract_error(err_body) << '\n';
        return false;
    }

    // Disable read timeout now that the stream is open so idle waiting never times out.
    set_recv_timeout(sock, 0);

    std::string line_buf;
    if (chunked) {
        std::string size_line;
        while (!stop.load() && read_line(fp, size_line)) {
            const std::size_t len = std::strtoul(size_line.c_str(), nullptr, 16);
            if (len == 0) {
                break;
            }
            std::string chunk(len, '\0');
            if (std::fread(chunk.data(), 1, len, fp) != len) {
                break;
            }
            line_buf += chunk;
            flush_lines(line_buf);

            std::string crlf;
            if (!read_line(fp, crlf)) {
                break;
            }
        }
    } else {
        std::string line;
        while (!stop.load() && read_line(fp, line)) {
            handle_ndjson_line(line);
        }
    }

    std::fclose(fp);

    if (stop.load()) {
        std::cerr << "Subscriber stopped.\n";
        return true;
    }

    std::cerr << "Broker disconnected\n";
    return false;
}
