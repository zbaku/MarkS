cmake_minimum_required(VERSION 3.22.1)
project(marks_native LANGUAGES C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

include_directories(${CMAKE_CURRENT_SOURCE_DIR}/include)

# 1. LD_PRELOAD shim for /dev/binder -> /dev/binderfs/binder and servicemanager.ready
add_library(binderfix SHARED binderfix.c)
target_compile_options(binderfix PRIVATE -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0 -fPIC)
target_link_libraries(binderfix PRIVATE dl)

# 2. Persistent Root Container Daemon (PIE executable packaged as libmarks_rootd.so)
add_executable(marks_rootd marks_rootd.c)
target_compile_options(marks_rootd PRIVATE -fPIE -D_GNU_SOURCE)
target_link_options(marks_rootd PRIVATE -pie)
set_target_properties(marks_rootd PROPERTIES
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}"
    OUTPUT_NAME "marks_rootd"
    PREFIX "lib"
    SUFFIX ".so"
)

# 3. Android Host Root bridge CLI client (PIE executable packaged as libmarks_asu.so -> /usr/local/bin/asu)
add_executable(marks_asu asu_client.c)
target_compile_options(marks_asu PRIVATE -fPIE -D_GNU_SOURCE)
target_link_options(marks_asu PRIVATE -pie)
set_target_properties(marks_asu PROPERTIES
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}"
    OUTPUT_NAME "marks_asu"
    PREFIX "lib"
    SUFFIX ".so"
)

# 4. libghostty-vt 1.0.1 JNI bridge & synchronous query engine
add_library(ghostty_vt SHARED IMPORTED)
set_target_properties(ghostty_vt PROPERTIES
    IMPORTED_LOCATION "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libghostty-vt.so"
)

add_library(marks_vt SHARED marks_vt_jni.c)
target_compile_options(marks_vt PRIVATE -D_GNU_SOURCE -Wall -Wextra)
target_link_libraries(marks_vt PRIVATE ghostty_vt log)
