cmake_minimum_required(VERSION 3.16)
project(lab4_clients LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# Shared contract path (used in Part 2 for gRPC code generation)
set(SHARED_PROTO_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../shared")
set(BROKER_PROTO "${SHARED_PROTO_DIR}/broker.proto")

add_executable(publisher src/publisher.cpp)
add_executable(subscriber src/subscriber.cpp)

if(MSVC)
    target_compile_options(publisher PRIVATE /W4)
    target_compile_options(subscriber PRIVATE /W4)
else()
    target_compile_options(publisher PRIVATE -Wall -Wextra -Wpedantic)
    target_compile_options(subscriber PRIVATE -Wall -Wextra -Wpedantic)
endif()

# Part 2 (gRPC) setup — uncomment and configure when implementing Part 2:
# find_package(Protobuf CONFIG REQUIRED)
# find_package(gRPC CONFIG REQUIRED)
# ... generate broker.pb.{h,cc} and broker.grpc.pb.{h,cc} from ${BROKER_PROTO} ...
