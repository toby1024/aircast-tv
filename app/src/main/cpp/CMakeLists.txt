cmake_minimum_required(VERSION 3.22.1)
project(aircast C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)

set(OPENSSL_PREBUILT_DIR "${CMAKE_CURRENT_SOURCE_DIR}/prebuilt/openssl")
add_library(openssl_crypto STATIC IMPORTED)
set_target_properties(openssl_crypto PROPERTIES
    IMPORTED_LOCATION "${OPENSSL_PREBUILT_DIR}/${ANDROID_ABI}/lib/libcrypto.a"
    INTERFACE_INCLUDE_DIRECTORIES "${OPENSSL_PREBUILT_DIR}/include"
)

set(LIBPLIST_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/libplist")
set(UXPLAY_LIB_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/uxplay/lib")

# ---------------------------------------------------------------------------
# libplist (static)
# ---------------------------------------------------------------------------
add_library(plist STATIC
    "${LIBPLIST_DIR}/libcnary/node.c"
    "${LIBPLIST_DIR}/libcnary/node_list.c"
    "${LIBPLIST_DIR}/src/base64.c"
    "${LIBPLIST_DIR}/src/bytearray.c"
    "${LIBPLIST_DIR}/src/hashtable.c"
    "${LIBPLIST_DIR}/src/ptrarray.c"
    "${LIBPLIST_DIR}/src/time64.c"
    "${LIBPLIST_DIR}/src/common.c"
    "${LIBPLIST_DIR}/src/xplist.c"
    "${LIBPLIST_DIR}/src/bplist.c"
    "${LIBPLIST_DIR}/src/jsmn.c"
    "${LIBPLIST_DIR}/src/jplist.c"
    "${LIBPLIST_DIR}/src/oplist.c"
    "${LIBPLIST_DIR}/src/out-default.c"
    "${LIBPLIST_DIR}/src/out-plutil.c"
    "${LIBPLIST_DIR}/src/out-limd.c"
    "${LIBPLIST_DIR}/src/plist.c"
)

target_include_directories(plist
    PUBLIC
        "${LIBPLIST_DIR}/include"
    PRIVATE
        "${LIBPLIST_DIR}/src"
        "${LIBPLIST_DIR}/libcnary/include"
)

target_compile_definitions(plist
    PUBLIC
        LIBPLIST_STATIC
    PRIVATE
        PACKAGE_VERSION="2.6.0"
        HAVE_STRNDUP=1
        HAVE_MEMMEM=1
        HAVE_LOCALTIME_R=1
        HAVE_GMTIME_R=1
        HAVE_STRPTIME=1
        HAVE_TIMEGM=1
        HAVE_TM_TM_GMTOFF=1
        HAVE_TM_TM_ZONE=1
)

target_compile_options(plist PRIVATE -O2 -fPIC -Wno-unused-parameter -Wno-sign-compare)

# ---------------------------------------------------------------------------
# UxPlay sub-libraries: llhttp, playfair, fairplay_v2, dnssd (mdnsd)
# ---------------------------------------------------------------------------
file(GLOB LLHTTP_SRCS "${UXPLAY_LIB_DIR}/llhttp/*.c")
add_library(llhttp STATIC ${LLHTTP_SRCS})
target_include_directories(llhttp PUBLIC "${UXPLAY_LIB_DIR}/llhttp")
target_compile_options(llhttp PRIVATE -O2 -fPIC)

file(GLOB PLAYFAIR_SRCS "${UXPLAY_LIB_DIR}/playfair/*.c")
add_library(playfair STATIC ${PLAYFAIR_SRCS})
target_include_directories(playfair PUBLIC "${UXPLAY_LIB_DIR}/playfair")
target_compile_options(playfair PRIVATE -O2 -fPIC)

file(GLOB FAIRPLAY_V2_SRCS "${UXPLAY_LIB_DIR}/fairplay_v2/*.c")
add_library(fairplay_v2 STATIC ${FAIRPLAY_V2_SRCS})
target_include_directories(fairplay_v2 PUBLIC "${UXPLAY_LIB_DIR}/fairplay_v2")
target_compile_definitions(fairplay_v2 PRIVATE OPENSSL_API_COMPAT=0x10101000L)
target_link_libraries(fairplay_v2 PRIVATE openssl_crypto)
target_compile_options(fairplay_v2 PRIVATE -O2 -fPIC)

file(GLOB MDNSD_SRCS "${UXPLAY_LIB_DIR}/mdnsd/*.c")
add_library(dnssd STATIC ${MDNSD_SRCS})
target_include_directories(dnssd PUBLIC "${UXPLAY_LIB_DIR}/mdnsd" "${UXPLAY_LIB_DIR}")
target_compile_definitions(dnssd PRIVATE
    STANDALONE
    TARGET_POSIX
    _LINUX
    _REENTRANT
)
target_compile_options(dnssd PRIVATE -O2 -fPIC)

# ---------------------------------------------------------------------------
# UxPlay airplay core (static)
# ---------------------------------------------------------------------------
file(GLOB AIRPLAY_SRCS "${UXPLAY_LIB_DIR}/*.c")
add_library(airplay STATIC ${AIRPLAY_SRCS})
target_include_directories(airplay
    PUBLIC
        "${UXPLAY_LIB_DIR}"
        "${UXPLAY_LIB_DIR}/mdnsd"
    PRIVATE
        "${UXPLAY_LIB_DIR}/playfair"
        "${UXPLAY_LIB_DIR}/fairplay_v2"
        "${UXPLAY_LIB_DIR}/llhttp"
)
target_compile_definitions(airplay
    PUBLIC
        OPENSSL_API_COMPAT=0x10101000L
    PRIVATE
        STANDALONE
        __STDC_CONSTANT_MACROS
        __STDC_LIMIT_MACROS
        TARGET_POSIX
        _LINUX
        _REENTRANT
        _LARGEFILE64_SOURCE
        _FILE_OFFSET_BITS=64
        NOHOLD
        PLIST_210
        PLIST_230
        SYS_ENDIAN_H
)
target_compile_options(airplay PRIVATE -O2 -fPIC -Wno-unused-parameter -Wno-sign-compare)
target_link_libraries(airplay
    PUBLIC
        playfair
        fairplay_v2
        dnssd
        llhttp
        plist
        openssl_crypto
)

# ---------------------------------------------------------------------------
# JNI + MediaCodec bridge (shared)
# ---------------------------------------------------------------------------
add_library(aircast SHARED
    aircast_jni.cpp
    video_decoder.cpp
    audio_decoder.cpp
)

target_include_directories(aircast PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}"
    "${UXPLAY_LIB_DIR}"
    "${UXPLAY_LIB_DIR}/mdnsd"
)

target_link_options(aircast PRIVATE "-Wl,-z,max-page-size=16384")

target_link_libraries(aircast PRIVATE
    airplay
    mediandk
    android
    log
)
