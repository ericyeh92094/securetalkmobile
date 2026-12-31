cmake_minimum_required(VERSION 3.22.1)

project(sherpa_onnx_qwen3_summary_jni LANGUAGES CXX)

add_library(sherpa-onnx-qwen3-summary SHARED IMPORTED)
set_target_properties(sherpa-onnx-qwen3-summary PROPERTIES
    IMPORTED_LOCATION "${CMAKE_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libsherpa-onnx-qwen3-summary.so")

add_library(sherpa-onnx-qwen3-summary-jni SHARED qwen3_summary_jni.cc)

target_include_directories(sherpa-onnx-qwen3-summary-jni PRIVATE
    "${CMAKE_SOURCE_DIR}/../../../../../..")

target_compile_features(sherpa-onnx-qwen3-summary-jni PRIVATE cxx_std_17)

target_link_libraries(sherpa-onnx-qwen3-summary-jni
    sherpa-onnx-qwen3-summary
    log)

if(ANDROID)
    target_link_options(sherpa-onnx-qwen3-summary-jni PRIVATE
        "-Wl,-z,max-page-size=16384")
endif()

