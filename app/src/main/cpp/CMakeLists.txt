cmake_minimum_required(VERSION 3.22.1)
project(story_mnn LANGUAGES CXX)

get_filename_component(STORY_ROOT "${CMAKE_CURRENT_LIST_DIR}/../../../.." ABSOLUTE)
set(STORY_NATIVE_ROOT "${STORY_ROOT}/.local-tts/ayato/native" CACHE PATH "Prepared MNN and cppjieba dependencies")

add_library(MNN SHARED IMPORTED)
set_target_properties(MNN PROPERTIES
    IMPORTED_LOCATION "${STORY_NATIVE_ROOT}/${ANDROID_ABI}/libMNN.so")
add_library(MNN_Express SHARED IMPORTED)
set_target_properties(MNN_Express PROPERTIES
    IMPORTED_LOCATION "${STORY_NATIVE_ROOT}/${ANDROID_ABI}/libMNN_Express.so")

add_library(story_mnn SHARED mnn_reader.cpp reader_jieba.cpp)
target_compile_features(story_mnn PRIVATE cxx_std_17)
target_compile_options(story_mnn PRIVATE -Wall -Wextra -fvisibility=hidden)
target_include_directories(story_mnn SYSTEM PRIVATE
    "${STORY_NATIVE_ROOT}/include"
    "${STORY_NATIVE_ROOT}/cppjieba/include"
    "${STORY_NATIVE_ROOT}/cppjieba/deps/limonp/include")
target_link_libraries(story_mnn PRIVATE MNN_Express MNN log)
target_link_options(story_mnn PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,--no-undefined")
