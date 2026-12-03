cmake_minimum_required(VERSION 3.22.1)
project(meshcall_native C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# ---- libopus (fetched from GitHub at configure time, built as a static lib) ----
include(FetchContent)
set(OPUS_BUILD_SHARED_LIBRARY OFF CACHE BOOL "" FORCE)
set(OPUS_BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(OPUS_BUILD_PROGRAMS OFF CACHE BOOL "" FORCE)
set(OPUS_INSTALL_PKG_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
set(OPUS_INSTALL_CMAKE_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
set(BUILD_TESTING OFF CACHE BOOL "" FORCE)

FetchContent_Declare(
    opus
    GIT_REPOSITORY https://github.com/xiph/opus.git
    GIT_TAG v1.5.2
    GIT_SHALLOW TRUE
)
FetchContent_MakeAvailable(opus)

# ---- our engine ----
add_library(meshcall SHARED
    voice_engine.cpp
    jni_bridge.cpp
)

target_compile_options(meshcall PRIVATE -Wall -Wextra -O2)
target_link_libraries(meshcall PRIVATE opus log)

# 16 KB page-size compatibility (required for new Play Store uploads targeting Android 15+)
target_link_options(meshcall PRIVATE "-Wl,-z,max-page-size=16384")
