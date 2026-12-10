#include <iostream>
#include <string>

int main(int argc, char* argv[]) {
    if (argc != 3) {
        std::cerr << "Usage: " << argv[0] << " <broker_address> <topic>\n";
        return 1;
    }

    const std::string brokerAddress = argv[1];
    const std::string topic = argv[2];

    std::cout << "Subscriber ready -> broker=" << brokerAddress
              << ", topic=" << topic << '\n';

    // TODO(Part 1): Connect to GET /topics/{topic}/stream
    //   Decode HTTP/1.1 chunked transfer encoding, split NDJSON lines by '\n',
    //   parse JSON {"id", "topic", "sender", "body", "time"}, and print:
    //     [<topic>] <sender>: <body>
    //   Detect clean disconnect / EOF and exit gracefully.

    return 0;
}
