cmake_minimum_required(VERSION 3.18.1)
project(usbaudio)

add_library(usbaudio SHARED usbaudio.cpp)
find_library(log-lib log)
target_link_libraries(usbaudio ${log-lib})
