# SPDX-License-Identifier: Apache-2.0

cmake_minimum_required(VERSION 3.20.0)

# The XIAO nRF52840 has no on-board debugger: flash through its UF2 bootloader
# (double-tap reset first) instead of the default nrfutil/J-Link runner.
# Unconditional on purpose: under sysbuild, BOARD is not set yet at this point
# (it arrives inside find_package), so an if(BOARD MATCHES ...) test is always
# false. This app only targets the XIAO.
set(BOARD_FLASH_RUNNER uf2)

find_package(Zephyr REQUIRED HINTS $ENV{ZEPHYR_BASE})
project(road_monitor)

target_sources(app PRIVATE src/main.c src/ble_stream.c src/monitor.c src/mekf.c
	       src/features.c src/ui.c src/nav.c src/nav_proto.c
	       src/lift.c src/gesture.c)
