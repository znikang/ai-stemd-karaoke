cmake_minimum_required(VERSION 3.22.1)
project(karaoke C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(oboe REQUIRED CONFIG)

# Shared with StemDJ: copied in by scripts/sync_core.sh (do not edit here).
set(CORE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../../../Core)

add_library(karaoke SHARED
    ${CORE_DIR}/StemEngine.cpp
    ${CORE_DIR}/BeatTracker.cpp
    ${CORE_DIR}/WavIO.cpp
    ${CORE_DIR}/Resampler.cpp
    ${CORE_DIR}/Separator.cpp
    AudioPlayer.cpp
    karaoke_jni.cpp)

target_include_directories(karaoke PRIVATE ${CORE_DIR} ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_options(karaoke PRIVATE -Wall -Wextra -O2)
target_link_libraries(karaoke oboe::oboe log android)
# Android 15+ devices may use 16 KB pages.
target_link_options(karaoke PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")
