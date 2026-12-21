cmake_minimum_required(VERSION 3.22.1)
project(pulsebridge_audio LANGUAGES C CXX)

include(FetchContent)

find_package(oboe REQUIRED CONFIG)

# Fetch official libopus 1.5.2 cleanly at configure time
FetchContent_Declare(
    opus
    GIT_REPOSITORY https://github.com/xiph/opus.git
    GIT_TAG v1.5.2
)
set(OPUS_BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(OPUS_BUILD_PROGRAMS OFF CACHE BOOL "" FORCE)
FetchContent_MakeAvailable(opus)

add_library(pulsebridge_audio SHARED
    jni_bridge.cpp
)

target_link_libraries(pulsebridge_audio
    PRIVATE
    oboe::oboe
    opus
    log
    android
)

# Workaround for Windows NDK 8.3 short paths (e.g. CLANG_~1.EXE) losing the 'clang++' argv[0] suffix
if(CMAKE_HOST_WIN32 AND CMAKE_CXX_COMPILER_ID STREQUAL "Clang")
    target_link_options(pulsebridge_audio PRIVATE "--driver-mode=g++")
endif()
