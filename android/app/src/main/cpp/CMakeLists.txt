cmake_minimum_required(VERSION 3.22.1)
project(nssc_native C)
set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

# SoXR 0.1.3: build the upstream high-quality and very-high-quality
# constant-rate engines for Android. Keep it dynamically linked so the LGPL
# library remains replaceable by users and is not folded into our JNI binary.
include(FetchContent)
set(BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)
set(WITH_OPENMP OFF CACHE BOOL "" FORCE)
set(WITH_LSR_BINDINGS OFF CACHE BOOL "" FORCE)
set(WITH_VR32 OFF CACHE BOOL "" FORCE)
set(WITH_CR32 ON CACHE BOOL "" FORCE)
set(WITH_CR64 ON CACHE BOOL "" FORCE)
set(WITH_CR32S OFF CACHE BOOL "" FORCE)
set(WITH_CR64S OFF CACHE BOOL "" FORCE)
set(WITH_PFFFT OFF CACHE BOOL "" FORCE)
set(WITH_DEV_TRACE OFF CACHE BOOL "" FORCE)
# SoXR's CMakeLists uses CMAKE_SOURCE_DIR for its module path. Add the
# upstream module directory first so its compiler/platform probes resolve
# correctly when SoXR is embedded as a subproject.
FetchContent_Declare(soxr
    GIT_REPOSITORY https://github.com/chirlu/soxr.git
    GIT_TAG 945b592b70470e29f917f4de89b4281fbbd540c0
    GIT_SHALLOW FALSE)
FetchContent_GetProperties(soxr)
if(NOT soxr_POPULATED)
    FetchContent_Populate(soxr)
endif()
list(PREPEND CMAKE_MODULE_PATH "${soxr_SOURCE_DIR}/cmake/Modules")
add_subdirectory("${soxr_SOURCE_DIR}" "${soxr_BINARY_DIR}" EXCLUDE_FROM_ALL)

# Upstream libFLAC 1.4.3: statically link the reference decoder into JNI.
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(BUILD_CXXLIBS OFF CACHE BOOL "" FORCE)
set(BUILD_PROGRAMS OFF CACHE BOOL "" FORCE)
set(BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(BUILD_DOCS OFF CACHE BOOL "" FORCE)
set(BUILD_UTILS OFF CACHE BOOL "" FORCE)
set(WITH_OGG OFF CACHE BOOL "" FORCE)
set(WITH_ASM OFF CACHE BOOL "" FORCE)
set(INSTALL_MANPAGES OFF CACHE BOOL "" FORCE)
set(INSTALL_PKGCONFIG_MODULES OFF CACHE BOOL "" FORCE)
set(INSTALL_CMAKE_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
FetchContent_Declare(flac
    GIT_REPOSITORY https://github.com/xiph/flac.git
    GIT_TAG 1.4.3
    GIT_SHALLOW FALSE)
FetchContent_GetProperties(flac)
if(NOT flac_POPULATED)
    FetchContent_Populate(flac)
endif()
add_subdirectory("${flac_SOURCE_DIR}" "${flac_BINARY_DIR}" EXCLUDE_FROM_ALL)
set(BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)

add_library(ssc_encoder_jni SHARED
    ssc_jni.c
    flac_jni.c
    ssc/ssc_encoder.c
    ssc/ssc_enc_alloc.c
    ssc/ssc_enc_analysis.c
    ssc/ssc_enc_bands.c
    ssc/ssc_enc_ec.c
    ssc/ssc_enc_energy.c
    ssc/ssc_enc_mdct.c
    ssc/ssc_enc_pitch.c
    ssc/ssc_enc_tables.c)
target_include_directories(ssc_encoder_jni PRIVATE ssc "${soxr_SOURCE_DIR}/src")
target_compile_options(ssc_encoder_jni PRIVATE -O2 -Wall)
target_link_libraries(ssc_encoder_jni PRIVATE soxr FLAC)

set(BTSTACK_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../upstream/btstack)
if(NOT EXISTS "${BTSTACK_ROOT}/src/hci.c")
    message(FATAL_ERROR "BTstack submodule missing; run git submodule update --init --recursive")
endif()
file(GLOB BTSTACK_CORE CONFIGURE_DEPENDS "${BTSTACK_ROOT}/src/*.c")
set(BTSTACK_CORE_EXCLUDE
    btstack_audio.c btstack_audio_generator.c btstack_audio_player.c btstack_audio_song.c
    btstack_lc3.c btstack_lc3_google.c btstack_lc3plus_fraunhofer.c btstack_resample.c
    btstack_sample_rate_compensation.c btstack_slip.c btstack_uart_slip_wrapper.c
    hci_transport_em9304_spi.c hci_transport_h4.c hci_transport_h5.c
    btstack_hid.c btstack_hid_parser.c btstack_base64_decoder.c btstack_base64_encoder.c)
foreach(source_name IN LISTS BTSTACK_CORE_EXCLUDE)
    list(FILTER BTSTACK_CORE EXCLUDE REGEX "/${source_name}$")
endforeach()
file(GLOB BTSTACK_BLE CONFIGURE_DEPENDS "${BTSTACK_ROOT}/src/ble/*.c")
list(FILTER BTSTACK_BLE EXCLUDE REGEX "/le_device_db_tlv\\.c$")
set(BTSTACK_CLASSIC
    ${BTSTACK_ROOT}/src/classic/a2dp.c
    ${BTSTACK_ROOT}/src/classic/a2dp_source.c
    ${BTSTACK_ROOT}/src/classic/a2dp_sink.c
    ${BTSTACK_ROOT}/src/classic/avdtp.c
    ${BTSTACK_ROOT}/src/classic/avdtp_acceptor.c
    ${BTSTACK_ROOT}/src/classic/avdtp_initiator.c
    ${BTSTACK_ROOT}/src/classic/avdtp_sink.c
    ${BTSTACK_ROOT}/src/classic/avdtp_source.c
    ${BTSTACK_ROOT}/src/classic/avdtp_util.c
    ${BTSTACK_ROOT}/src/classic/avrcp.c
    ${BTSTACK_ROOT}/src/classic/avrcp_controller.c
    ${BTSTACK_ROOT}/src/classic/avrcp_target.c
    ${BTSTACK_ROOT}/src/classic/rfcomm.c
    ${BTSTACK_ROOT}/src/classic/hfp.c
    ${BTSTACK_ROOT}/src/classic/hfp_ag.c
    ${BTSTACK_ROOT}/src/classic/hfp_gsm_model.c
    ${BTSTACK_ROOT}/src/classic/hid_host.c
    ${BTSTACK_ROOT}/src/classic/sdp_client.c
    ${BTSTACK_ROOT}/src/classic/sdp_client_rfcomm.c
    ${BTSTACK_ROOT}/src/classic/sdp_server.c
    ${BTSTACK_ROOT}/src/classic/sdp_util.c
    btstack_link_key_db_file.c)
add_library(btstack_host SHARED
    btstack_jni.c
    ${BTSTACK_CORE}
    ${BTSTACK_BLE}
    ${BTSTACK_CLASSIC}
    ${BTSTACK_ROOT}/platform/posix/btstack_run_loop_posix.c
    ${BTSTACK_ROOT}/3rd-party/rijndael/rijndael.c
    ${BTSTACK_ROOT}/3rd-party/micro-ecc/uECC.c)
target_include_directories(btstack_host PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${BTSTACK_ROOT}/src
    ${BTSTACK_ROOT}/src/classic
    ${BTSTACK_ROOT}/src/ble
    ${BTSTACK_ROOT}/platform/posix
    ${BTSTACK_ROOT}/3rd-party/micro-ecc
    ${BTSTACK_ROOT}/3rd-party/rijndael)
target_compile_options(btstack_host PRIVATE -O2 -Wall -Wno-unused-parameter -include ${CMAKE_CURRENT_SOURCE_DIR}/btstack_config.h)
target_compile_definitions(btstack_host PRIVATE MAX_NR_LE_DEVICE_DB_ENTRIES=16)
find_library(log-lib log)
target_link_libraries(btstack_host PRIVATE ${log-lib})
