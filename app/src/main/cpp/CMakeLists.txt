cmake_minimum_required(VERSION 3.22.1)
project(cinematic_flow)
add_library(cinematic_flow SHARED cinematic_flow.cpp)
target_compile_options(cinematic_flow PRIVATE -O3 -ffast-math -fno-exceptions -fno-rtti)
