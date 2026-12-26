cmake_minimum_required(VERSION 3.20.0)

# The XIAO nRF52840 has no on-board debugger: flash through its UF2 bootloader
# (double-tap reset first) instead of the default nrfutil/J-Link runner.
# Unconditional on purpose: under sysbuild, BOARD is not set yet at this point
# (it arrives inside find_package), so an if(BOARD MATCHES ...) test is always
# false. This app only targets the XIAO.
set(BOARD_FLASH_RUNNER uf2)

# TFLite Micro is an optional Zephyr module that this SDK did not fetch; use
# the copy cloned into nRF/modules (pinned to the SDK's revision fcc760af).
list(APPEND EXTRA_ZEPHYR_MODULES ${CMAKE_CURRENT_LIST_DIR}/../modules/tflite-micro)

find_package(Zephyr REQUIRED HINTS $ENV{ZEPHYR_BASE})
project(tensorflow_hello_world)

# These samples use local static initialization. Since Zephyr doesn't support the
# C++ ABI for thread-safe initialization of local statics and the constructors don't
# appear to require thread safety, we turn it off in the C++ compiler.
set(NO_THREADSAFE_STATICS $<TARGET_PROPERTY:compiler-cpp,no_threadsafe_statics>)
zephyr_compile_options($<$<COMPILE_LANGUAGE:CXX>:${NO_THREADSAFE_STATICS}>)

file(GLOB app_sources src/*)
target_sources(app PRIVATE ${app_sources})
