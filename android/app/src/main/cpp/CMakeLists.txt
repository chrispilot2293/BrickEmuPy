cmake_minimum_required(VERSION 3.22.1)
project(tamaemu_android C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

add_library(tamaemu SHARED
    tamaemu_jni.c
    tamaemu/cpu.c
    tamaemu/mem.c
    tamaemu/periph.c
    tamaemu/lcd.c
    tamaemu/device.c
    tamaemu/state.c
    tamaemu/tamasave.c
    tamaemu/pn512.c
    tamaemu/nfcpeer.c
    tamaemu/link.c
    tamaemu/disasm.c
)

target_include_directories(tamaemu PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/tamaemu
)

target_compile_options(tamaemu PRIVATE
    -O3
    -fno-strict-aliasing
    -Wno-unused-parameter
    -Wno-unused-function
    -Wno-sign-compare
)

find_library(log-lib log)
find_library(m-lib m)

target_link_libraries(tamaemu
    ${log-lib}
    ${m-lib}
)
