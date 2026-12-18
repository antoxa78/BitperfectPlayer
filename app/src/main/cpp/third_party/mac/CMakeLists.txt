# Monkey's Audio SDK 13.61 (BSD-3-Clause), decoder subset.
#
# The upstream CMakeLists.txt builds the full SDK, a CLI and an install tree.
# BitperfectPlayer only needs the decoder, so this local file lists the files
# used by CAPEInfo/CAPEDecompress and leaves APE_SUPPORT_COMPRESS disabled in
# Shared/All.h. Keep the vendored sources pristine otherwise.

cmake_minimum_required(VERSION 3.22.1)
project(ape_decoder CXX)

set(CMAKE_CXX_STANDARD 11)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(MAC_SHARED_SOURCES
    Source/Shared/BufferIO.cpp
    Source/Shared/CharacterHelper.cpp
    Source/Shared/CircleBuffer.cpp
    Source/Shared/CPUFeatures.cpp
    Source/Shared/CRC.cpp
    Source/Shared/GlobalFunctions.cpp
    Source/Shared/MemoryIO.cpp
    Source/Shared/Semaphore.cpp
    Source/Shared/StdLibFileIO.cpp
    Source/Shared/Thread.cpp
    Source/Shared/WholeFileIO.cpp
)

set(MAC_DECODER_SOURCES
    Source/MACLib/APEDecompress.cpp
    Source/MACLib/APEDecompressCore.cpp
    Source/MACLib/APEHeader.cpp
    Source/MACLib/APEInfo.cpp
    Source/MACLib/APELink.cpp
    Source/MACLib/APETag.cpp
    Source/MACLib/FloatTransform.cpp
    Source/MACLib/Interim.cpp
    Source/MACLib/MACLib.cpp
    Source/MACLib/MACProgressHelper.cpp
    Source/MACLib/MD5.cpp
    Source/MACLib/NewPredictor.cpp
    Source/MACLib/NNFilter.cpp
    Source/MACLib/NNFilterGeneric.cpp
    Source/MACLib/Prepare.cpp
    Source/MACLib/UnBitArray.cpp
    Source/MACLib/UnBitArrayBase.cpp
    Source/MACLib/Old/AntiPredictorExtraHighOld.cpp
    Source/MACLib/Old/AntiPredictorFastOld.cpp
    Source/MACLib/Old/AntiPredictorHighOld.cpp
    Source/MACLib/Old/AntiPredictorNormalOld.cpp
    Source/MACLib/Old/AntiPredictorOld.cpp
    Source/MACLib/Old/APEDecompressCoreOld.cpp
    Source/MACLib/Old/APEDecompressOld.cpp
    Source/MACLib/Old/NewPredictorOld.cpp
    Source/MACLib/Old/UnBitArrayOld.cpp
    Source/MACLib/Old/UnMACOld.cpp
)

# ARM64 always has NEON. On armeabi-v7a the NDK does not enable NEON by
# default, so this file falls back to the empty (generic) implementation and
# NNFilter.cpp keeps using DecompressGeneric. That preserves compatibility with
# the small number of 32-bit devices without NEON.
if(ANDROID_ABI STREQUAL "arm64-v8a" OR ANDROID_ABI STREQUAL "armeabi-v7a")
    list(APPEND MAC_DECODER_SOURCES Source/MACLib/NNFilterNeon.cpp)
endif()

add_library(ape_decoder STATIC
    ${MAC_SHARED_SOURCES}
    ${MAC_DECODER_SOURCES}
)

# Use Source/Shared (the internal copy) rather than Shared: both contain
# IAPEIO.h/IAPETag.h and adding both directories makes those headers
# redefine IAPEIO/SeekMethod in the same translation unit.
target_include_directories(ape_decoder PUBLIC
    ${CMAKE_CURRENT_SOURCE_DIR}/Source/Shared
    ${CMAKE_CURRENT_SOURCE_DIR}/Source/MACLib
)

target_compile_definitions(ape_decoder PUBLIC
    PLATFORM_ANDROID
    _FILE_OFFSET_BITS=64
)

target_compile_options(ape_decoder PRIVATE
    -ffunction-sections
    -fdata-sections
    -fvisibility=hidden
    # The upstream SDK predates Clang's consistent-override warning and is
    # intentionally kept close to pristine.
    -Wno-inconsistent-missing-override
)
