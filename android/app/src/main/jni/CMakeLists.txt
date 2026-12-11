cmake_minimum_required(VERSION 3.22)
project("sillygirl-adb")

set(CMAKE_CXX_STANDARD 17)

add_compile_options(-Werror=format -fdata-sections -ffunction-sections -fno-exceptions -fno-rtti -fno-threadsafe-statics)

if (NOT CMAKE_BUILD_TYPE STREQUAL "Debug")
    add_compile_options(-Os -flto -fvisibility=hidden -fvisibility-inlines-hidden)
    add_link_options(-flto -Wl,--exclude-libs,ALL -Wl,--gc-sections -Wl,--strip-all)
else ()
    add_definitions(-DDEBUG)
endif ()

find_package(boringssl REQUIRED CONFIG)
find_package(cxx REQUIRED CONFIG)

# PTY bridge for the Linux sandbox terminal (forkpty + termios + waitpid).
add_library(pty_bridge SHARED
    pty_bridge.c)
target_link_libraries(pty_bridge log)

# JNI bridge for mihomo dual-protocol proxy core (dlopen libmihomo.so at runtime).
add_library(mihomo_jni SHARED
    mihomo_jni.c)
target_link_libraries(mihomo_jni log dl)

add_library(adb SHARED
    adb_pairing.cpp)

target_link_libraries(adb log boringssl::crypto_static cxx::cxx)

if (NOT CMAKE_BUILD_TYPE STREQUAL "Debug")
    add_custom_command(TARGET adb POST_BUILD
            COMMAND ${CMAKE_STRIP} --remove-section=.comment "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}/libadb.so")
endif ()
