# Tele Dock voice bridge: JNI glue + prebuilt TinyASR static library.
# Enabled from build.gradle.kts only when prebuilt/<abi>/libtinyasr.a
# exists (built by tools/build-tinyasr-android.sh), so a checkout
# without the native library still builds and the app reports voice
# dictation as unavailable instead of failing to install.
cmake_minimum_required(VERSION 3.22)
project(teledock_voice)

add_library(tinyasr STATIC IMPORTED)
set_target_properties(tinyasr PROPERTIES
    IMPORTED_LOCATION
    ${CMAKE_CURRENT_SOURCE_DIR}/prebuilt/${ANDROID_ABI}/libtinyasr.a)

add_library(teledock_voice SHARED tinyasr_jni.cpp)
target_compile_features(teledock_voice PRIVATE cxx_std_17)
# TinyASR is a Rust static library: it needs the Android system libs
# Rust's std links against (log/dl/m) plus pthread via libc.
target_link_libraries(teledock_voice tinyasr log dl m)
