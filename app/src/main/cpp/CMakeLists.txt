cmake_minimum_required(VERSION 3.22.1)
project(framepulse LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(framepulse SHARED
    memory_engine.cpp
    fps_engine.cpp
    jni_bridge.cpp
)

target_include_directories(framepulse PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
)

target_link_libraries(framepulse
    android
    log
    dl
)

# Align LOAD segments to 16 KB for Android 15+ devices
target_link_options(framepulse PRIVATE "-Wl,-z,max-page-size=16384")
