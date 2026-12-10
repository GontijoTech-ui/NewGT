cmake_minimum_required(VERSION 3.22.1)
project("nido_native")

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Flags obrigatórias / recomendadas antes de add_subdirectory no Android NDK
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)

# Mantém RTTI e exceções alinhados ao Android NDK
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -frtti -fexceptions")

# Otimizações específicas para ARM64 (Android)
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(GGML_CPU_KLEIDIAI ON CACHE BOOL "" FORCE)
    set(GGML_CPU_ARM_REPACK ON CACHE BOOL "" FORCE)
endif()

# Ajuste o caminho abaixo para a pasta onde está o código-fonte do llama.cpp
add_subdirectory(../../../../llama.cpp llama_build)

# Sua biblioteca JNI (ajuste o nome do arquivo .cpp conforme o seu projeto)
add_library(nido_jni SHARED
    src/main/cpp/native-lib.cpp
)

find_library(log-lib log)

target_include_directories(nido_jni PRIVATE
    src/main/cpp
    ../../../../llama.cpp/include
    ../../../../llama.cpp/ggml/include
)

target_link_libraries(nido_jni PRIVATE
    llama
    ggml
    ${log-lib}
    android
)
