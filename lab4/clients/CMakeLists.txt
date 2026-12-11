cmake_minimum_required(VERSION 3.20)

project(lab4_clients LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 23)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_EXPORT_COMPILE_COMMANDS ON)

set(SHARED_PROTO_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../shared")
set(BROKER_PROTO "${SHARED_PROTO_DIR}/broker.proto")

find_package(nlohmann_json 3.11 QUIET)
if(NOT nlohmann_json_FOUND)
    include(FetchContent)
    FetchContent_Declare(
        nlohmann_json
        URL https://github.com/nlohmann/json/releases/download/v3.12.0/json.tar.xz
        DOWNLOAD_EXTRACT_TIMESTAMP TRUE
    )
    FetchContent_MakeAvailable(nlohmann_json)
endif()

set(COMPILE_OPTIONS
    -Wall
    -Wextra
    -Wpedantic
    -Werror
    -Wshadow
    -Wconversion
    -Wsign-conversion
    -Wnull-dereference
)

add_executable(publisher src/publisher.cpp src/http_transport.cpp)
add_executable(subscriber src/subscriber.cpp src/http_transport.cpp)

foreach(target publisher subscriber)
    target_include_directories(${target} PRIVATE include)
    target_link_libraries(${target} PRIVATE nlohmann_json::nlohmann_json)
    target_compile_options(${target} PRIVATE ${COMPILE_OPTIONS})
endforeach()

# Part 2 (gRPC): enabled automatically when Protobuf and gRPC dev packages are installed
find_package(Protobuf CONFIG QUIET)
if(NOT Protobuf_FOUND)
    find_package(Protobuf QUIET)
endif()
find_package(gRPC CONFIG QUIET)
find_program(PROTOC_BIN protoc)
find_program(GRPC_CPP_PLUGIN grpc_cpp_plugin)

if(Protobuf_FOUND AND gRPC_FOUND AND PROTOC_BIN AND GRPC_CPP_PLUGIN)
    find_package(Threads REQUIRED)

    set(GEN_DIR "${CMAKE_CURRENT_BINARY_DIR}/generated")
    file(MAKE_DIRECTORY "${GEN_DIR}")

    set(PB_SRC "${GEN_DIR}/broker.pb.cc")
    set(PB_HDR "${GEN_DIR}/broker.pb.h")
    set(GRPC_SRC "${GEN_DIR}/broker.grpc.pb.cc")
    set(GRPC_HDR "${GEN_DIR}/broker.grpc.pb.h")

    add_custom_command(
        OUTPUT "${PB_SRC}" "${PB_HDR}" "${GRPC_SRC}" "${GRPC_HDR}"
        COMMAND "${PROTOC_BIN}"
        ARGS "--cpp_out=${GEN_DIR}"
             "--grpc_out=${GEN_DIR}"
             "--plugin=protoc-gen-grpc=${GRPC_CPP_PLUGIN}"
             -I "${SHARED_PROTO_DIR}"
             "${BROKER_PROTO}"
        DEPENDS "${BROKER_PROTO}"
        VERBATIM
    )

    # Generated protobuf/gRPC files compiled without strict -Werror
    add_library(broker_proto STATIC "${PB_SRC}" "${GRPC_SRC}")
    target_include_directories(broker_proto SYSTEM PUBLIC "${GEN_DIR}")
    target_link_libraries(broker_proto PUBLIC gRPC::grpc++ protobuf::libprotobuf Threads::Threads)

    if(Protobuf_VERSION VERSION_LESS "3.21")
        set(GRPC_CXX_STANDARD 17)
    else()
        set(GRPC_CXX_STANDARD 20)
    endif()
    set_target_properties(broker_proto PROPERTIES CXX_STANDARD ${GRPC_CXX_STANDARD})

    add_library(grpc_transport STATIC src/grpc_transport.cpp)
    target_include_directories(grpc_transport PUBLIC include)
    target_link_libraries(grpc_transport PUBLIC broker_proto)
    target_compile_options(grpc_transport PRIVATE ${COMPILE_OPTIONS})
    set_target_properties(grpc_transport PROPERTIES CXX_STANDARD ${GRPC_CXX_STANDARD})

    foreach(target publisher subscriber)
        target_compile_definitions(${target} PRIVATE ENABLE_GRPC)
        target_link_libraries(${target} PRIVATE grpc_transport)
    endforeach()

    message(STATUS "gRPC support enabled in publisher and subscriber (--grpc)")
else()
    message(WARNING
        "gRPC support disabled (Protobuf/gRPC dev packages not found). "
        "Install on Fedora with: sudo dnf install grpc-devel protobuf-devel grpc-plugins"
    )
endif()
