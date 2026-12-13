cmake_minimum_required(VERSION 3.19)
project(simple LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 14)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(simple "${UPSTREAM}/simple")
set(cppjieba "${UPSTREAM}/cppjieba")

include("${simple}/contrib/CMakeRC.cmake")
cmrc_add_resource_library(resources TYPE OBJECT NAMESPACE pinyin_text LICENSES.txt)
if(EXISTS "${simple}/contrib/jieba.z")
    cmrc_add_resources(resources WHENCE "${simple}" "${simple}/contrib/jieba.z")
else()
    cmrc_add_resources(resources WHENCE "${simple}" "${simple}/contrib/pinyin.txt")
    add_executable(readings export_pinyin.cpp "${simple}/src/pinyin.cc")
    target_include_directories(readings PRIVATE "${simple}/src")
    target_link_libraries(readings PRIVATE resources)
endif()

add_library(simple SHARED "${simple}/src/entry.cc" "${simple}/src/simple_tokenizer.cc"
    "${simple}/src/simple_highlight.cc" "${simple}/src/pinyin.cc")
target_compile_definitions(simple PRIVATE USE_JIEBA=1)
target_compile_options(simple PRIVATE "-ffile-prefix-map=${UPSTREAM}=." -Wno-deprecated-declarations)
target_include_directories(simple PRIVATE "${simple}/contrib/sqlite3" "${cppjieba}/include" "${cppjieba}/deps")
target_link_libraries(simple PRIVATE resources z)

file(WRITE "${CMAKE_BINARY_DIR}/exports.map"
    "{ global: sqlite3_simple_init; fts5_simple_*; simple_highlight*; simple_snippet; local: *; };")
target_link_options(simple PRIVATE "-Wl,--version-script=${CMAKE_BINARY_DIR}/exports.map")
if(ANDROID)
    # Strip at link time so the build ID doesn't depend on temporary DWARF paths.
    target_link_options(simple PRIVATE -Wl,-z,max-page-size=16384,--strip-all)
endif()
