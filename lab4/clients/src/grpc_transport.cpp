#include "grpc_transport.h"

#include "broker.grpc.pb.h"

#include <grpcpp/grpcpp.h>

#include <chrono>
#include <iostream>
#include <string>
#include <thread>

namespace {

constexpr int kTimeoutSeconds = 5;

bool is_disconnect(grpc::StatusCode code) {
    return code == grpc::StatusCode::UNAVAILABLE ||
           code == grpc::StatusCode::DEADLINE_EXCEEDED ||
           code == grpc::StatusCode::CANCELLED;
}

} // namespace

bool grpc_publish(
    const Address& addr,
    std::string_view topic,
    std::string_view sender,
    std::string_view body,
    std::string_view token) {
    auto channel = grpc::CreateChannel(addr.host_port(), grpc::InsecureChannelCredentials());
    auto stub = broker::Broker::NewStub(channel);

    grpc::ClientContext context;
    context.set_deadline(std::chrono::system_clock::now() + std::chrono::seconds(kTimeoutSeconds));
    if (!token.empty()) {
        context.AddMetadata("authorization", "Bearer " + std::string{token});
    }

    broker::PublishRequest request;
    request.set_topic(std::string{topic});
    request.set_sender(std::string{sender});
    request.set_body(std::string{body});

    broker::PublishReply reply;
    const grpc::Status status = stub->Publish(&context, request, &reply);

    if (status.ok()) {
        std::cout << "[published] id=" << reply.id() << '\n';
        return true;
    }
    if (is_disconnect(status.error_code())) {
        std::cerr << "Broker disconnected\n";
        return false;
    }

    if (status.error_code() == grpc::StatusCode::UNAUTHENTICATED) {
        std::cerr << "[error UNAUTHENTICATED] " << status.error_message() << '\n';
    } else if (status.error_code() == grpc::StatusCode::PERMISSION_DENIED) {
        std::cerr << "[error PERMISSION_DENIED] " << status.error_message() << '\n';
    } else {
        std::cerr << "[error] " << status.error_message() << '\n';
    }
    return true;
}

bool grpc_subscribe(
    const Address& addr,
    std::string_view topic,
    const std::atomic<bool>& stop) {
    auto channel = grpc::CreateChannel(addr.host_port(), grpc::InsecureChannelCredentials());
    auto stub = broker::Broker::NewStub(channel);

    grpc::ClientContext context;
    broker::SubscribeRequest request;
    request.set_topic(std::string{topic});

    auto reader = stub->Subscribe(&context, request);

    std::atomic<bool> done{false};
    std::thread cancel_watcher([&]() {
        while (!done.load()) {
            if (stop.load()) {
                context.TryCancel();
                return;
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(50));
        }
    });

    broker::Message msg;
    while (reader->Read(&msg)) {
        print_message(msg.topic(), msg.sender(), msg.body());
    }

    const grpc::Status status = reader->Finish();
    done.store(true);
    cancel_watcher.join();

    if (stop.load()) {
        std::cerr << "Subscriber stopped.\n";
        return true;
    }
    if (status.ok() || is_disconnect(status.error_code())) {
        std::cerr << "Broker disconnected\n";
        return false;
    }

    std::cerr << "[error] " << status.error_message() << '\n';
    return false;
}
