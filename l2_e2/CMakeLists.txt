#
# Copyright (c) 2016 Intel Corporation
#
# SPDX-License-Identifier: Apache-2.0
#

cmake_minimum_required(VERSION 3.20.0)

# The XIAO nRF52840 has no on-board debugger: flash through its UF2 bootloader
# (double-tap reset first) instead of the default nrfutil/J-Link runner.
if(BOARD MATCHES "^xiao_ble")
  set(BOARD_FLASH_RUNNER uf2)
endif()

find_package(Zephyr REQUIRED HINTS $ENV{ZEPHYR_BASE})
project(nrf_connect_sdk_fundamentals)

target_sources(app PRIVATE src/main.c)
