cmake_minimum_required(VERSION 3.22.1)
project(caption_rbt3 LANGUAGES CXX)

add_library(caption-rbt3 SHARED rbt3.cpp)
target_compile_features(caption-rbt3 PRIVATE cxx_std_17)
target_include_directories(caption-rbt3 SYSTEM PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/onnxruntime")
target_link_options(caption-rbt3 PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")
target_link_libraries(caption-rbt3 PRIVATE dl)
