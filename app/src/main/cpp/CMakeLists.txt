cmake_minimum_required(VERSION 3.22.1)
project(mimi_llama LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(LLAMA_CPP_DIR "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp")

add_library(mimi_llama SHARED
    llama_bridge.cpp
)

find_library(LOG_LIB log)
find_library(ANDROID_LIB android)

if(EXISTS "${LLAMA_CPP_DIR}/CMakeLists.txt")
    message(STATUS "Mimi: Found llama.cpp at ${LLAMA_CPP_DIR} - building REAL offline Gemma backend")

    set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_APP OFF CACHE BOOL "" FORCE)
    set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
    set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
    set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
    set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
    set(GGML_NATIVE OFF CACHE BOOL "" FORCE)

    add_subdirectory("${LLAMA_CPP_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/llama_build" EXCLUDE_FROM_ALL)

    target_compile_definitions(mimi_llama PRIVATE MIMI_HAS_LLAMA_CPP=1)
    target_include_directories(mimi_llama PRIVATE
        "${LLAMA_CPP_DIR}/include"
        "${LLAMA_CPP_DIR}/ggml/include"
    )
    target_link_libraries(mimi_llama
        llama
        ${LOG_LIB}
        ${ANDROID_LIB}
    )
else()
    message(WARNING "Mimi: llama.cpp not found at ${LLAMA_CPP_DIR}. Building diagnostic stub library. Clone ggml-org/llama.cpp into app/src/main/cpp/llama.cpp (done automatically in GitHub Actions) for real offline GGUF inference.")
    target_compile_definitions(mimi_llama PRIVATE MIMI_HAS_LLAMA_CPP=0)
    target_link_libraries(mimi_llama
        ${LOG_LIB}
        ${ANDROID_LIB}
    )
endif()

target_compile_options(mimi_llama PRIVATE
    -O3
    -fvisibility=hidden
    -Wall
    -Wno-unused-parameter
)
