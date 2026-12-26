# SPDX-License-Identifier: Apache-2.0

cmake_minimum_required(VERSION 3.20.0)

# The XIAO nRF52840 has no on-board debugger: flash through its UF2 bootloader
# (double-tap reset first) instead of the default nrfutil/J-Link runner.
# Unconditional on purpose: under sysbuild, BOARD is not set yet at this point
# (it arrives inside find_package), so an if(BOARD MATCHES ...) test is always
# false. This app only targets the XIAO.
set(BOARD_FLASH_RUNNER uf2)

find_package(Zephyr REQUIRED HINTS $ENV{ZEPHYR_BASE})
project(imu_ml)

target_sources(app PRIVATE src/main.c)

# ml/train.py writes src/model.h. Decide here rather than with __has_include:
# the define changes the compile command, so ccache cannot reuse a no-model build.
if(EXISTS ${CMAKE_CURRENT_SOURCE_DIR}/src/model.h)
  target_compile_definitions(app PRIVATE HAVE_MODEL=1)
endif()
