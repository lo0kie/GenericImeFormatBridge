cmake_minimum_required(VERSION 3.22.1)
project(genericime LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

add_library(genericime_native SHARED
    native_bridge.cpp
)

find_library(LOG_LIB log)
target_link_libraries(genericime_native ${LOG_LIB} dl)
