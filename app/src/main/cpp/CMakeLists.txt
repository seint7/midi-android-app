cmake_minimum_required(VERSION 3.22.1)

project(native_fluidsynth)

add_library(native_fluidsynth SHARED native_fluidsynth.cpp)

add_library(fluidsynth SHARED IMPORTED)
set_target_properties(fluidsynth PROPERTIES
    IMPORTED_LOCATION "${CMAKE_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libfluidsynth.so"
)

target_include_directories(native_fluidsynth PRIVATE
    "${CMAKE_SOURCE_DIR}/fluidsynth_include"
)

target_link_libraries(native_fluidsynth
    fluidsynth
    android
    log
)
