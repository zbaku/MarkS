cmake_minimum_required(VERSION 3.22.1)
project(marks_native LANGUAGES C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

include_directories(
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}/include
)

# 1. Persistent Root Container Daemon + per-session PTY worker (libmarks_rootd.so)
add_executable(marks_rootd
    rootd/rootd_main.c
    rootd/rootd_util.c
    rootd/rootd_mount.c
    rootd/rootd_session.c
    rootd/rootd_pty_worker.c
    rootd/rootd_hostexec.c
    rootd/rootd_tar.c
)
target_compile_options(marks_rootd PRIVATE
    -fPIE -D_GNU_SOURCE -Wall -Wextra
    -fstack-protector-strong -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=2
)
target_link_options(marks_rootd PRIVATE -pie -Wl,-z,relro -Wl,-z,now -Wl,-z,noexecstack)
set_target_properties(marks_rootd PROPERTIES
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}"
    OUTPUT_NAME "marks_rootd"
    PREFIX "lib"
    SUFFIX ".so"
)

# 2. Android Host Root bridge CLI client (libmarks_asu.so -> /usr/local/bin/asu)
add_executable(marks_asu asu_client.c)
target_compile_options(marks_asu PRIVATE
    -fPIE -D_GNU_SOURCE -Wall -Wextra
    -fstack-protector-strong -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=2
)
target_link_options(marks_asu PRIVATE -pie -Wl,-z,relro -Wl,-z,now -Wl,-z,noexecstack)
set_target_properties(marks_asu PROPERTIES
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}"
    OUTPUT_NAME "marks_asu"
    PREFIX "lib"
    SUFFIX ".so"
)

# 3. Zero-dependency Android App Bridge CLI (libmarks_bridge.so -> /usr/local/bin/marks-bridge)
add_executable(marks_bridge marks_bridge_cli.c)
target_compile_options(marks_bridge PRIVATE
    -fPIE -D_GNU_SOURCE -Wall -Wextra
    -fstack-protector-strong -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=2
)
target_link_options(marks_bridge PRIVATE -pie -Wl,-z,relro -Wl,-z,now -Wl,-z,noexecstack)
set_target_properties(marks_bridge PROPERTIES
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}"
    OUTPUT_NAME "marks_bridge"
    PREFIX "lib"
    SUFFIX ".so"
)

# 4. libghostty-vt 1.0.1 modular JNI bridge (libmarks_vt.so)
add_library(ghostty_vt SHARED IMPORTED)
set_target_properties(ghostty_vt PROPERTIES
    IMPORTED_LOCATION "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libghostty-vt.so"
)

add_library(marks_vt SHARED
    vt/marks_vt_session.c
    vt/marks_vt_callbacks.c
    vt/marks_vt_snapshot.c
    vt/marks_vt_input.c
    vt/marks_vt_utf8.c
    vt/marks_vt_iolog.c
)
target_compile_options(marks_vt PRIVATE
    -D_GNU_SOURCE -Wall -Wextra
    -fstack-protector-strong -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=2
)
target_link_options(marks_vt PRIVATE -Wl,-z,relro -Wl,-z,now -Wl,-z,noexecstack)
target_link_libraries(marks_vt PRIVATE ghostty_vt log)
