cmake_minimum_required(VERSION 3.22.1)
project(MundoEngine LANGUAGES CXX)

add_library(MundoEngine SHARED
    MundoCore.cpp
)

# Static OpenSSL (arm64) for in-native panel RSA verification. Symbols are
# hidden with --exclude-libs so plugins that statically link their own
# OpenSSL are not affected by symbol interposition.
set(MUNDO_PREBUILT ${CMAKE_CURRENT_SOURCE_DIR}/prebuilt/${ANDROID_ABI})
add_library(crypto STATIC IMPORTED)
set_target_properties(crypto PROPERTIES
    IMPORTED_LOCATION ${MUNDO_PREBUILT}/libcrypto.a
)
target_include_directories(MundoEngine PRIVATE ${MUNDO_PREBUILT})

find_library(log-lib log)
find_library(dl-lib dl)
find_library(z-lib z)

target_link_libraries(MundoEngine
    crypto
    ${z-lib}
    ${log-lib}
    ${dl-lib}
    "-Wl,--exclude-libs,libcrypto.a"
)
