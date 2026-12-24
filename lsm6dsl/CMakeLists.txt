# SPDX-License-Identifier: Apache-2.0

cmake_minimum_required(VERSION 3.20.0)

# The XIAO nRF52840 has no on-board debugger: flash through its UF2 bootloader
# (double-tap reset first) instead of the default nrfutil/J-Link runner.
# Must come before find_package(Zephyr), which picks the runner.
if(BOARD MATCHES "^xiao_ble")
  set(BOARD_FLASH_RUNNER uf2)
endif()

find_package(Zephyr REQUIRED HINTS $ENV{ZEPHYR_BASE})
project(lsm6dsl)

FILE(GLOB app_sources src/*.c)
target_sources(app PRIVATE ${app_sources})
