cmake_minimum_required(VERSION 3.22.1)
project(gtstore_llama_jni LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

set(LLAMA_CPP_DIR "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp")

if(NOT EXISTS "${LLAMA_CPP_DIR}/CMakeLists.txt")
    message(FATAL_ERROR "Diretorio llama.cpp nao encontrado em ${LLAMA_CPP_DIR}")
endif()

# Opcoes alinhadas com o build do projeto
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)

add_subdirectory("${LLAMA_CPP_DIR}" llama_build)

# Coloca o teu ficheiro JNI aqui (ex.: gtstore_llama_jni.cpp)
set(JNI_SOURCES
    gtstore_llama_jni.cpp
)

add_library(gtstore_llama_jni SHARED
    ${JNI_SOURCES}
)

target_include_directories(gtstore_llama_jni PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}"
    "${LLAMA_CPP_DIR}/include"
    "${LLAMA_CPP_DIR}/ggml/include"
)

find_library(log-lib log)

target_link_libraries(gtstore_llama_jni PRIVATE
    llama
    ggml
    ${log-lib}
)
