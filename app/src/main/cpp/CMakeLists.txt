cmake_minimum_required(VERSION 3.22.1)
project(fujijni LANGUAGES C)

set(LIBFUJI_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/third_party/libfuji")

# ---------------------------------------------------------------------------
# 1. fp_core (parser profili D185/XML di libfuji)
# ---------------------------------------------------------------------------
add_library(fp_core STATIC
    "${LIBFUJI_ROOT}/fp/src/d185.c"
    "${LIBFUJI_ROOT}/fp/src/data.c"
    "${LIBFUJI_ROOT}/fp/src/ezxml.c"
    "${LIBFUJI_ROOT}/fp/src/xml.c"
)

target_include_directories(fp_core PUBLIC
    "${LIBFUJI_ROOT}/fp/src"
)

target_compile_definitions(fp_core PRIVATE
    EZXML_NOMMAP
    _DEFAULT_SOURCE
    _POSIX_C_SOURCE=200809L
)

target_compile_options(fp_core PRIVATE
    -std=c11
    -Wno-unused-parameter
    -Wno-sign-compare
    -Wno-unused-variable
)

# ---------------------------------------------------------------------------
# 2. libpict_core (camlib/libpict senza backend desktop/CLI/log)
# ---------------------------------------------------------------------------
add_library(libpict_core STATIC
    "${LIBFUJI_ROOT}/libpict/src/operations.c"
    "${LIBFUJI_ROOT}/libpict/src/packet.c"
    "${LIBFUJI_ROOT}/libpict/src/enums.c"
    "${LIBFUJI_ROOT}/libpict/src/data.c"
    "${LIBFUJI_ROOT}/libpict/src/enum_dump.c"
    "${LIBFUJI_ROOT}/libpict/src/lib.c"
    "${LIBFUJI_ROOT}/libpict/src/canon.c"
    "${LIBFUJI_ROOT}/libpict/src/liveview.c"
    "${LIBFUJI_ROOT}/libpict/src/ml.c"
    "${LIBFUJI_ROOT}/libpict/src/conv.c"
    "${LIBFUJI_ROOT}/libpict/src/generic.c"
    "${LIBFUJI_ROOT}/libpict/src/transport.c"
    "${LIBFUJI_ROOT}/libpict/src/ip.c"
    "${LIBFUJI_ROOT}/libpict/src/bind.c"
    "${LIBFUJI_ROOT}/libpict/src/stuff.c"
)

target_include_directories(libpict_core PUBLIC
    "${LIBFUJI_ROOT}/libpict/src"
)

target_compile_definitions(libpict_core PRIVATE
    _DEFAULT_SOURCE
    _POSIX_C_SOURCE=200809L
)

target_compile_options(libpict_core PRIVATE
    -std=c11
    -Wno-unused-parameter
    -Wno-sign-compare
    -Wno-unused-variable
)

# ---------------------------------------------------------------------------
# 3. libfuji_core (protocollo Fujifilm PTP/IP & PTP/USB)
# ---------------------------------------------------------------------------
add_library(libfuji_core STATIC
    "${LIBFUJI_ROOT}/lib/fuji.c"
    "${LIBFUJI_ROOT}/lib/data.c"
    "${LIBFUJI_ROOT}/lib/discovery.c"
    "${LIBFUJI_ROOT}/lib/fuji_usb.c"
    "${LIBFUJI_ROOT}/lib/exif.c"
)

target_include_directories(libfuji_core PUBLIC
    "${LIBFUJI_ROOT}/lib"
)

target_compile_definitions(libfuji_core PRIVATE
    _DEFAULT_SOURCE
    _POSIX_C_SOURCE=200809L
)

target_compile_options(libfuji_core PRIVATE
    -std=c11
    -Wno-unused-parameter
    -Wno-sign-compare
    -Wno-unused-variable
)

target_link_libraries(libfuji_core PUBLIC
    libpict_core
    fp_core
)

# ---------------------------------------------------------------------------
# 4. fujijni (bridge JNI + bound socket POSIX + backend USB Host Android)
# ---------------------------------------------------------------------------
add_library(fujijni SHARED
    bound_socket.c
    usb_transport.c
    fuji_jni.c
)

target_include_directories(fujijni PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}"
    "${LIBFUJI_ROOT}/lib"
    "${LIBFUJI_ROOT}/fp/src"
    "${LIBFUJI_ROOT}/libpict/src"
)

target_compile_definitions(fujijni PRIVATE
    _DEFAULT_SOURCE
    _POSIX_C_SOURCE=200809L
)

target_compile_options(fujijni PRIVATE
    -std=c11
    -Wall
    -Wextra
    -Wno-unused-parameter
    -Werror=incompatible-pointer-types
)

target_link_options(fujijni PRIVATE "-Wl,-z,max-page-size=16384")

find_library(ANDROID_LIB android REQUIRED)
find_library(LOG_LIB log REQUIRED)

target_link_libraries(fujijni PRIVATE
    libfuji_core
    libpict_core
    fp_core
    ${ANDROID_LIB}
    ${LOG_LIB}
)
