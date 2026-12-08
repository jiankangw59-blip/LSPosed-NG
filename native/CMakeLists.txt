cmake_minimum_required(VERSION 3.22)
project(lsposed_ng_native LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_C_STANDARD 11)

# Slim C++ baseline: no exceptions, no RTTI, hidden symbols, dead-code GC.
set(LSPN_SLIM_FLAGS
    -fno-exceptions
    -fno-rtti
    -fno-threadsafe-statics
    -fvisibility=hidden
    -fvisibility-inlines-hidden
    -ffunction-sections
    -fdata-sections
    -Wall
    -Wextra
)

set(LSPN_LINK_FLAGS
    -Wl,--gc-sections
    -Wl,--exclude-libs,ALL
    -Wl,-z,max-page-size=16384
)

# 1. Ultra-slim Zygisk Loader (`zygisk/<abi>.so`) — ZERO STL runtime dependency!
add_library(zygisk_loader SHARED
    zygisk/loader.cpp
    common/uds_client.cpp
)
target_include_directories(zygisk_loader PRIVATE common zygisk)
target_compile_options(zygisk_loader PRIVATE ${LSPN_SLIM_FLAGS} -Os)
target_link_options(zygisk_loader PRIVATE ${LSPN_LINK_FLAGS} -Wl,--strip-all)
target_link_libraries(zygisk_loader PRIVATE log)

# 2. Slim `dex2oat` wrapper binary — ZERO STL runtime dependency!
add_executable(dex2oat_wrapper
    dex2oat/dex2oat_wrapper.cpp
    common/uds_client.cpp
)
target_include_directories(dex2oat_wrapper PRIVATE common)
target_compile_options(dex2oat_wrapper PRIVATE ${LSPN_SLIM_FLAGS} -Os)
target_link_options(dex2oat_wrapper PRIVATE ${LSPN_LINK_FLAGS} -Wl,--strip-all)

# 3. Minimal `libpreload.so` — ZERO STL runtime dependency!
add_library(preload SHARED
    preload/preload.cpp
)
target_compile_options(preload PRIVATE ${LSPN_SLIM_FLAGS} -Os)
target_link_options(preload PRIVATE ${LSPN_LINK_FLAGS} -Wl,--strip-all)

# 4. ART Hook Engine & JNI Bridge (`liblspd_bridge.so`) — reuses upstream LSPlant + Dobby static!
# Paths are injected by CI (GitHub Actions builds LSPlant standalone + Dobby static).
set(LSPLANT_INCLUDE_DIR "" CACHE PATH "Path to LSPlant include dir (lsplant.hpp)")
set(LSPLANT_STATIC_LIB "" CACHE FILEPATH "Path to liblsplant_static.a / liblsplant.a")
set(DEX_BUILDER_STATIC_LIB "" CACHE FILEPATH "Optional path to libdex_builder_static.a")
set(LSPLANT_CXX_INCLUDE_DIR "" CACHE PATH "Optional path to org.lsposed.libcxx include dir")
set(LSPLANT_CXX_STATIC_LIB "" CACHE FILEPATH "Optional path to standalone static libcxx.a")
set(DOBBY_INCLUDE_DIR "" CACHE PATH "Path to Dobby include dir (dobby.h)")
set(DOBBY_STATIC_LIB "" CACHE FILEPATH "Path to libdobby.a")

if (LSPLANT_INCLUDE_DIR AND LSPLANT_STATIC_LIB AND DOBBY_INCLUDE_DIR AND DOBBY_STATIC_LIB)
    add_library(lspd_bridge SHARED
        bridge/lsplant_bridge.cpp
        bridge/elf_resolver.cpp
        common/uds_client.cpp
    )
    target_include_directories(lspd_bridge PRIVATE
        common
        bridge
        "${LSPLANT_INCLUDE_DIR}"
        "${DOBBY_INCLUDE_DIR}"
    )
    if (LSPLANT_CXX_INCLUDE_DIR AND EXISTS "${LSPLANT_CXX_INCLUDE_DIR}")
        target_include_directories(lspd_bridge SYSTEM PRIVATE "${LSPLANT_CXX_INCLUDE_DIR}")
        target_compile_options(lspd_bridge PRIVATE -nostdinc++)
    endif()
    target_compile_options(lspd_bridge PRIVATE ${LSPN_SLIM_FLAGS} -O2)
    target_link_options(lspd_bridge PRIVATE ${LSPN_LINK_FLAGS} -Wl,--strip-all)
    target_link_libraries(lspd_bridge PRIVATE
        "${LSPLANT_STATIC_LIB}"
        "${DOBBY_STATIC_LIB}"
        log
        z
    )
    if (DEX_BUILDER_STATIC_LIB AND EXISTS "${DEX_BUILDER_STATIC_LIB}")
        target_link_libraries(lspd_bridge PRIVATE "${DEX_BUILDER_STATIC_LIB}")
    endif()
    if (LSPLANT_CXX_STATIC_LIB AND EXISTS "${LSPLANT_CXX_STATIC_LIB}")
        target_link_libraries(lspd_bridge PRIVATE "${LSPLANT_CXX_STATIC_LIB}")
    endif()
else()
    message(WARNING "LSPLANT_* or DOBBY_* paths not provided; skipping lspd_bridge target")
endif()
