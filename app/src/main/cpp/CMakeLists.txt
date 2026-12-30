cmake_minimum_required(VERSION 3.22)
project(elite CXX)
set(CMAKE_CXX_STANDARD 17)
# Always optimised: an unoptimised pipeline is too slow to judge on a phone.
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -O3 -ffast-math -Wall")
add_library(elite SHARED core.cpp raw.cpp jni.cpp)
target_link_libraries(elite jnigraphics log)
