cmake_minimum_required(VERSION 3.22.1)
project(hires_native LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# Optional: switch USB direct backend to libusb Android FD patch if bundled externally.
# Default OFF uses the built-in zero-dependency Linux usbdevfs UAC1/UAC2 isochronous driver
# operating directly on Android UsbDeviceConnection.getFileDescriptor().
option(HIRES_USE_LIBUSB "Use libusb Android wrapped-FD backend instead of native usbdevfs" OFF)

set(RUST_CORE_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../crates/hires-audio-core")
set(RUST_INCLUDE_DIR "${RUST_CORE_ROOT}/include")

# Resolve prebuilt Rust static library produced by Cargo NDK Gradle task
set(RUST_LIB_PATH "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libhires_audio_core.a")
if(NOT EXISTS "${RUST_LIB_PATH}")
    # Fallback search inside cargo target triple directories
    if(ANDROID_ABI STREQUAL "arm64-v8a")
        set(RUST_TRIPLE "aarch64-linux-android")
    elseif(ANDROID_ABI STREQUAL "armeabi-v7a")
        set(RUST_TRIPLE "armv7-linux-androideabi")
    elseif(ANDROID_ABI STREQUAL "x86_64")
        set(RUST_TRIPLE "x86_64-linux-android")
    else()
        set(RUST_TRIPLE "i686-linux-android")
    endif()
    set(RUST_LIB_PATH "${RUST_CORE_ROOT}/target/${RUST_TRIPLE}/release/libhires_audio_core.a")
endif()

add_library(hires_audio_core STATIC IMPORTED GLOBAL)
set_target_properties(hires_audio_core PROPERTIES
    IMPORTED_LOCATION "${RUST_LIB_PATH}"
    INTERFACE_INCLUDE_DIRECTORIES "${RUST_INCLUDE_DIR}"
)

add_library(hires_native SHARED
    usb_direct_engine.cpp
    aaudio_fallback_engine.cpp
    audio_router.cpp
    jni_bridge.cpp
)

target_include_directories(hires_native PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}"
    "${RUST_INCLUDE_DIR}"
)

target_compile_options(hires_native PRIVATE
    -Wall -Wextra -Wno-unused-parameter -O3 -fvisibility=hidden
)

# Google Oboe (via Android Gradle Prefab: com.google.oboe:oboe:1.9.3) with clean AAudio fallback
find_package(oboe CONFIG QUIET)
if(oboe_FOUND)
    message(STATUS "MCKW/HiResPlayer: Linking Google Oboe Prefab (oboe::oboe)")
    target_compile_definitions(hires_native PRIVATE HIRES_USE_OBOE=1)
    set(AUDIO_FALLBACK_LIB oboe::oboe)
else()
    message(STATUS "HiResPlayer: Oboe Prefab not found; linking Android NDK libaaudio directly")
    set(AUDIO_FALLBACK_LIB aaudio)
endif()

if(HIRES_USE_LIBUSB)
    find_package(libusb CONFIG REQUIRED)
    target_compile_definitions(hires_native PRIVATE HIRES_USE_LIBUSB=1)
    target_link_libraries(hires_native PRIVATE libusb::usb-1.0)
endif()

find_library(LOG_LIB log)
find_library(ANDROID_LIB android)

target_link_libraries(hires_native PRIVATE
    hires_audio_core
    ${AUDIO_FALLBACK_LIB}
    ${LOG_LIB}
    ${ANDROID_LIB}
)
