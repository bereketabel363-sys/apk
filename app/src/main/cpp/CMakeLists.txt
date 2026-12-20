cmake_minimum_required(VERSION 3.22.1)
project(ccllama LANGUAGES C CXX)

set(CMAKE_BUILD_TYPE Release)
set(BUILD_SHARED_LIBS OFF)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)

add_subdirectory(llama.cpp ${CMAKE_BINARY_DIR}/llama_build)

add_library(ccllama SHARED llama_jni.cpp)
target_link_libraries(ccllama llama ggml android log)
