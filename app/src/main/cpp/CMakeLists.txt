cmake_minimum_required(VERSION 3.22)
project(snapreel_vp9 LANGUAGES C)

include(ExternalProject)
find_program(VPX_MAKE NAMES gmake make REQUIRED)

set(vpx_target generic-gnu)
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(vpx_target arm64-android-gcc)
elseif(ANDROID_ABI STREQUAL "armeabi-v7a")
    set(vpx_target armv7-android-gcc)
endif()

set(vpx_compiler "${CMAKE_C_COMPILER} --target=${CMAKE_C_COMPILER_TARGET}")
set(vpx_prefix "${CMAKE_CURRENT_BINARY_DIR}/libvpx")
ExternalProject_Add(libvpx_source
    URL "https://codeload.github.com/webmproject/libvpx/tar.gz/refs/tags/v1.17.0"
    URL_HASH SHA256=1020f184046187baa2985dbde38e0691f49c44088bca7a1842b0236c6081dc0a
    PREFIX "${vpx_prefix}"
    CONFIGURE_COMMAND "${CMAKE_COMMAND}" -E env
        "CC=${vpx_compiler}" "CXX=${CMAKE_C_COMPILER}++ --target=${CMAKE_C_COMPILER_TARGET}"
        "AS=${vpx_compiler} -c" "LD=${vpx_compiler}"
        "AR=${CMAKE_AR}" "STRIP=${CMAKE_STRIP}"
        sh <SOURCE_DIR>/configure --target=${vpx_target} --enable-pic --enable-vp9-highbitdepth
        --size-limit=4096x4096
        --disable-vp8 --disable-vp9-encoder --disable-examples --disable-tools --disable-docs --disable-unit-tests
    BUILD_COMMAND "${VPX_MAKE}" -j2 libvpx.a
    BUILD_BYPRODUCTS <BINARY_DIR>/libvpx.a
    INSTALL_COMMAND ""
)
ExternalProject_Get_Property(libvpx_source SOURCE_DIR BINARY_DIR)

add_library(snapreel_vp9 SHARED vp9_decoder.c)
add_dependencies(snapreel_vp9 libvpx_source)
target_compile_features(snapreel_vp9 PRIVATE c_std_11)
# The playback test APK uses Debug, so optimize its per-frame pixel conversion too.
target_compile_options(snapreel_vp9 PRIVATE "$<$<CONFIG:Debug>:-O3>")
target_include_directories(snapreel_vp9 PRIVATE "${SOURCE_DIR}")
target_link_libraries(snapreel_vp9 PRIVATE "${BINARY_DIR}/libvpx.a" android m)
