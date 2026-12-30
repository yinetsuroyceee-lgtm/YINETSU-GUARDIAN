cmake_minimum_required(VERSION 3.18.1)
project(yinetsu_native LANGUAGES CXX)

# Keep the starter self-contained: no separate libc++_shared.so must be packaged.
set(ANDROID_STL c++_static CACHE STRING "Yinetsu native C++ runtime" FORCE)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

add_library(yinetsu_native SHARED
    native_engine.cpp
    jni_bridge.cpp
    time_hooks.cpp
)

target_compile_definitions(yinetsu_native PRIVATE
    YINETSU_NATIVE_VERSION="0.1.0"
)

target_compile_options(yinetsu_native PRIVATE
    -Wall
    -Wextra
    -Wpedantic
    -fvisibility=hidden
    -ffunction-sections
    -fdata-sections
)

target_link_options(yinetsu_native PRIVATE
    -Wl,--gc-sections
    -Wl,-z,max-page-size=16384
    -Wl,-z,common-page-size=16384
)
