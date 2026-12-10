#include <iostream>
#include <string>

int main(int argc, char* argv[]) {
    if (argc < 4 || argc > 5) {
        std::cerr << "Usage: " << argv[0]
                  << " <broker_address> <topic> <sender> [token]\n";
        return 1;
    }

    const std::string brokerAddress = argv[1];
    const std::string topic = argv[2];
    const std::string sender = argv[3];
    const std::string token = (argc == 5) ? argv[4] : "";

    std::cout << "Publisher ready -> broker=" << brokerAddress
              << ", topic=" << topic
              << ", sender=" << sender << '\n';

    // TODO(Part 1): For each line read from std::cin, send
    //   POST /topics/{topic}/messages
    //   Headers: Content-Type: application/json
    //            Authorization: Bearer <token> (when token is provided)
    //   Body: {"sender": "<sender>", "body": "<line>"}
    //   Handle 202 Accepted, 400, 401, 403, and broker disconnects cleanly.
    std::string line;
    while (std::getline(std::cin, line)) {
        if (line.empty()) {
            continue;
        }
        std::cout << "[stub] would publish to '" << topic << "' as '" << sender
                  << "': " << line << '\n';
    }

    return 0;
}
