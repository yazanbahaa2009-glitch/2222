cmake_minimum_required(VERSION 3.22.1)
project("native-lib" LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(native-lib SHARED native-lib.cpp)

target_compile_options(native-lib PRIVATE -Wall -Wextra -Wpedantic)
