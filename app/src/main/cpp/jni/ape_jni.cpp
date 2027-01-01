/*
 * JNI bridge for the vendored Monkey's Audio SDK.
 *
 * The decoder is driven through APE::IAPEIO, which is implemented here on top
 * of the Kotlin SacdRandomAccess interface. That gives APE playback the same
 * local/SMB/content:// support as the WavPack and SACD readers, without ever
 * copying a whole album into a cache file.
 *
 * APE::CAPEDecompress decodes on its own worker thread. The callbacks below
 * therefore attach to the JVM when they are entered from that thread, and
 * detach again before returning.
 */
#include <jni.h>
#include <android/log.h>

#include <pthread.h>

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>

#include "All.h"
#include "IAPEIO.h"
#include "IAPETag.h"
#include "MACLib.h"

#define LOG_TAG "ApeBridge"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct ApeCtx;

class JavaApeIO : public APE::IAPEIO {
public:
    explicit JavaApeIO(ApeCtx *ctx) : m_ctx(ctx) {}

    int Open(const APE::str_utfn *, bool) override { return APE_ERROR_SUCCESS; }
    int Close() override { return APE_ERROR_SUCCESS; }
    int Read(void *pBuffer, APE::int64 nBytesToRead, APE::int64 *pBytesRead) override;
    int Write(const void *, APE::int64, APE::int64 *) override { return APE_ERROR_UNDEFINED; }
    int Seek(APE::int64 nPosition, APE::SeekMethod nMethod) override;
    int Create(const APE::str_utfn *) override { return APE_ERROR_UNDEFINED; }
    int Delete() override { return APE_ERROR_UNDEFINED; }
    int SetEOF() override { return APE_ERROR_UNDEFINED; }
    unsigned char *GetBuffer(int *) override { return APE_NULL; }
    APE::int64 GetPosition() override { return m_pos; }
    APE::int64 GetSize() override;

private:
    ApeCtx *m_ctx;
    APE::int64 m_pos = 0;
};

struct ApeCtx {
    JavaVM *vm = nullptr;
    jobject reader = nullptr;
    jmethodID read = nullptr;
    jmethodID length = nullptr;
    jbyteArray readBuffer = nullptr;
    jsize readBufferLength = 0;

    JavaApeIO *io = nullptr;
    APE::IAPEDecompress *decoder = nullptr;

    int sampleRate = 0;
    int channels = 0;
    int bitsPerSample = 0;
    int bytesPerSample = 0;
    int blockAlign = 0;
    APE::int64 totalBlocks = 0;
    int formatFlags = 0;
    int fileVersion = 0;
    int averageBitrate = 0;
    int lengthMs = 0;
};

/* APE's callback may run on the loader thread (header/tag parsing) or on the
 * decoder's worker thread; make sure both have a JNIEnv. */
JNIEnv *getEnv(ApeCtx *ctx, bool *attached) {
    *attached = false;
    if (!ctx || !ctx->vm) return nullptr;
    JNIEnv *env = nullptr;
    const jint result = ctx->vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (result == JNI_OK) return env;
    if (result != JNI_EDETACHED) return nullptr;
    if (ctx->vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return nullptr;
    *attached = true;
    return env;
}

int JavaApeIO::Read(void *pBuffer, APE::int64 nBytesToRead, APE::int64 *pBytesRead) {
    if (pBytesRead) *pBytesRead = 0;
    if (!m_ctx || !pBuffer || nBytesToRead <= 0 || nBytesToRead > 0x7FFFFFFF) {
        return APE_ERROR_IO_READ;
    }

    bool attached = false;
    JNIEnv *env = getEnv(m_ctx, &attached);
    if (!env) return APE_ERROR_IO_READ;

    int result = APE_ERROR_IO_READ;
    do {
        const jsize wanted = static_cast<jsize>(nBytesToRead);
        if (!m_ctx->readBuffer || m_ctx->readBufferLength < wanted) {
            jbyteArray local = env->NewByteArray(wanted);
            if (!local) {
                env->ExceptionClear();
                break;
            }
            jbyteArray global = static_cast<jbyteArray>(env->NewGlobalRef(local));
            env->DeleteLocalRef(local);
            if (!global) break;
            if (m_ctx->readBuffer) env->DeleteGlobalRef(m_ctx->readBuffer);
            m_ctx->readBuffer = global;
            m_ctx->readBufferLength = wanted;
        }

        jint read = env->CallIntMethod(m_ctx->reader, m_ctx->read,
                                          static_cast<jlong>(m_pos), m_ctx->readBuffer, wanted);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            break;
        }
        if (read < 0) break;
        if (read > wanted) read = wanted;
        if (read > 0) {
            env->GetByteArrayRegion(m_ctx->readBuffer, 0, read,
                                       static_cast<jbyte *>(pBuffer));
        }
        m_pos += read;
        if (pBytesRead) *pBytesRead = read;
        result = APE_ERROR_SUCCESS;
    } while (false);

    if (attached) m_ctx->vm->DetachCurrentThread();
    return result;
}

int JavaApeIO::Seek(APE::int64 nPosition, APE::SeekMethod nMethod) {
    APE::int64 target = nPosition;
    if (nMethod == APE::SeekFileCurrent) {
        target = m_pos + nPosition;
    } else if (nMethod == APE::SeekFileEnd) {
        const APE::int64 size = GetSize();
        if (size < 0) return APE_ERROR_IO_READ;
        target = size + nPosition;
    }
    if (target < 0) return APE_ERROR_IO_READ;
    m_pos = target;
    return APE_ERROR_SUCCESS;
}

APE::int64 JavaApeIO::GetSize() {
    if (!m_ctx) return -1;
    bool attached = false;
    JNIEnv *env = getEnv(m_ctx, &attached);
    if (!env) return -1;
    jlong size = env->CallLongMethod(m_ctx->reader, m_ctx->length);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        size = -1;
    }
    if (attached) m_ctx->vm->DetachCurrentThread();
    return static_cast<APE::int64>(size);
}

pthread_mutex_t g_methodLock = PTHREAD_MUTEX_INITIALIZER;
jmethodID g_readMethod = nullptr;
jmethodID g_lengthMethod = nullptr;

bool resolveReaderMethods(JNIEnv *env) {
    pthread_mutex_lock(&g_methodLock);
    if (!g_readMethod || !g_lengthMethod) {
        jclass cls = env->FindClass("com/antoxa78/bitperfectplayer/SacdRandomAccess");
        if (cls) {
            g_readMethod = env->GetMethodID(cls, "read", "(J[BI)I");
            g_lengthMethod = env->GetMethodID(cls, "length", "()J");
            env->DeleteLocalRef(cls);
        }
        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
            g_readMethod = nullptr;
            g_lengthMethod = nullptr;
        }
    }
    const bool ok = g_readMethod != nullptr && g_lengthMethod != nullptr;
    pthread_mutex_unlock(&g_methodLock);
    return ok;
}

ApeCtx *handleToCtx(jlong handle) {
    return reinterpret_cast<ApeCtx *>(static_cast<intptr_t>(handle));
}

void destroyCtx(JNIEnv *env, ApeCtx *ctx) {
    if (!ctx) return;
    delete ctx->decoder;
    ctx->decoder = nullptr;
    delete ctx->io;
    ctx->io = nullptr;
    if (ctx->readBuffer) {
        env->DeleteGlobalRef(ctx->readBuffer);
        ctx->readBuffer = nullptr;
    }
    if (ctx->reader) {
        env->DeleteGlobalRef(ctx->reader);
        ctx->reader = nullptr;
    }
    delete ctx;
}

std::string jsonEscape(const char *value) {
    std::string out;
    if (!value) return out;
    for (const unsigned char *p = reinterpret_cast<const unsigned char *>(value); *p; ++p) {
        switch (*p) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (*p < 0x20) {
                    char escaped[7];
                    snprintf(escaped, sizeof(escaped), "\\u%04x", *p);
                    out += escaped;
                } else {
                    out.push_back(static_cast<char>(*p));
                }
                break;
        }
    }
    return out;
}

std::string tagField(APE::IAPETag *tag, const APE::str_utfn *name) {
    if (!tag) return {};
    char buffer[4096];
    int characters = static_cast<int>(sizeof(buffer));
    if (tag->GetFieldString(name, buffer, &characters, true) != APE_ERROR_SUCCESS || characters <= 0) {
        return {};
    }
    if (characters >= static_cast<int>(sizeof(buffer))) characters = sizeof(buffer) - 1;
    buffer[characters] = 0;
    return jsonEscape(buffer);
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_antoxa78_bitperfectplayer_ApeBridge_nativeOpen(
    JNIEnv *env, jobject, jobject reader, jlong startBlock, jlong finishBlock) {
    if (!reader || !resolveReaderMethods(env)) return 0;

    JavaVM *vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK || !vm) return 0;

    auto *ctx = new ApeCtx();
    ctx->vm = vm;
    ctx->reader = env->NewGlobalRef(reader);
    if (!ctx->reader) {
        delete ctx;
        return 0;
    }
    ctx->read = g_readMethod;
    ctx->length = g_lengthMethod;
    ctx->io = new JavaApeIO(ctx);

    // Create the info object first so an APE link (.apl) can pass the source
    // file's start/finish block range into the decompressor. A normal .ape
    // passes -1/-1 and decodes the whole file.
    int error = APE_ERROR_UNDEFINED;
    APE::IAPEInfo *info = CreateIAPEInfo(&error, ctx->io);
    if (!info || error != APE_ERROR_SUCCESS) {
        LOGE("CreateIAPEInfo failed: %d", error);
        delete info;
        destroyCtx(env, ctx);
        return 0;
    }
    ctx->decoder = CreateIAPEDecompressEx2(
        info, static_cast<int>(startBlock), static_cast<int>(finishBlock), &error);
    if (!ctx->decoder || error != APE_ERROR_SUCCESS) {
        LOGE("CreateIAPEDecompressEx2(%lld, %lld) failed: %d",
             static_cast<long long>(startBlock), static_cast<long long>(finishBlock), error);
        destroyCtx(env, ctx);
        return 0;
    }

    // One worker keeps the custom I/O strictly sequential; the APE decoder is
    // fast enough in single-threaded mode and this avoids concurrent SMB reads.
    ctx->decoder->SetNumberOfThreads(1);

    ctx->sampleRate = static_cast<int>(ctx->decoder->GetInfo(APE::IAPEDecompress::APE_INFO_SAMPLE_RATE));
    ctx->channels = static_cast<int>(ctx->decoder->GetInfo(APE::IAPEDecompress::APE_INFO_CHANNELS));
    ctx->bitsPerSample = static_cast<int>(ctx->decoder->GetInfo(APE::IAPEDecompress::APE_INFO_BITS_PER_SAMPLE));
    ctx->bytesPerSample = static_cast<int>(ctx->decoder->GetInfo(APE::IAPEDecompress::APE_INFO_BYTES_PER_SAMPLE));
    ctx->blockAlign = static_cast<int>(ctx->decoder->GetInfo(APE::IAPEDecompress::APE_INFO_BLOCK_ALIGN));
    // DECOMPRESS_* reflects an APE link's block range; the INFO_* variants
    // describe the whole source image.
    ctx->totalBlocks = ctx->decoder->GetInfo(APE::IAPEDecompress::APE_DECOMPRESS_TOTAL_BLOCKS);
    ctx->formatFlags = static_cast<int>(ctx->decoder->GetInfo(APE::IAPEDecompress::APE_INFO_FORMAT_FLAGS));
    ctx->fileVersion = static_cast<int>(ctx->decoder->GetInfo(APE::IAPEDecompress::APE_INFO_FILE_VERSION));
    ctx->averageBitrate = static_cast<int>(ctx->decoder->GetInfo(APE::IAPEDecompress::APE_DECOMPRESS_AVERAGE_BITRATE));
    ctx->lengthMs = static_cast<int>(ctx->decoder->GetInfo(APE::IAPEDecompress::APE_DECOMPRESS_LENGTH_MS));

    if (ctx->sampleRate <= 0 || ctx->channels <= 0 || ctx->bitsPerSample <= 0 ||
        ctx->blockAlign <= 0 || ctx->totalBlocks <= 0) {
        LOGE("APE header incomplete (rate=%d ch=%d bits=%d align=%d blocks=%lld)",
             ctx->sampleRate, ctx->channels, ctx->bitsPerSample, ctx->blockAlign,
             static_cast<long long>(ctx->totalBlocks));
        destroyCtx(env, ctx);
        return 0;
    }

    LOGI("Opened APE version=%d rate=%d ch=%d bits=%d blocks=%lld",
         ctx->fileVersion, ctx->sampleRate, ctx->channels, ctx->bitsPerSample,
         static_cast<long long>(ctx->totalBlocks));
    return static_cast<jlong>(reinterpret_cast<intptr_t>(ctx));
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_antoxa78_bitperfectplayer_ApeBridge_nativeInfo(JNIEnv *env, jobject, jlong handle) {
    ApeCtx *ctx = handleToCtx(handle);
    const jlong values[10] = {
        ctx ? ctx->sampleRate : 0,
        ctx ? ctx->channels : 0,
        ctx ? ctx->bitsPerSample : 0,
        ctx ? ctx->blockAlign : 0,
        ctx ? ctx->totalBlocks : 0,
        ctx ? ctx->formatFlags : 0,
        ctx ? ctx->fileVersion : 0,
        ctx ? ctx->averageBitrate : 0,
        ctx ? ctx->lengthMs : 0,
        ctx ? ctx->bytesPerSample : 0,
    };
    jlongArray result = env->NewLongArray(10);
    if (result) env->SetLongArrayRegion(result, 0, 10, values);
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_antoxa78_bitperfectplayer_ApeBridge_nativeReadPcm(
    JNIEnv *env, jobject, jlong handle, jbyteArray out, jint blocks) {
    ApeCtx *ctx = handleToCtx(handle);
    if (!ctx || !ctx->decoder || !out || blocks <= 0) return -1;

    const jsize capacity = env->GetArrayLength(out);
    const jsize maxBlocks = capacity / ctx->blockAlign;
    if (maxBlocks <= 0) return -1;
    if (blocks > maxBlocks) blocks = maxBlocks;

    jbyte *data = env->GetByteArrayElements(out, nullptr);
    if (!data) return -1;

    APE::int64 retrieved = 0;
    APE::IAPEDecompress::APE_GET_DATA_PROCESSING processing = {
        true,  // float -> integer/float playback representation
        true,  // signed 8-bit -> Android's unsigned 8-bit PCM
        true,  // big-endian source -> little-endian PCM
    };
    const int result = ctx->decoder->GetData(reinterpret_cast<unsigned char *>(data), blocks,
                                             &retrieved, &processing);
    env->ReleaseByteArrayElements(out, data, 0);
    if (result != APE_ERROR_SUCCESS || retrieved < 0) {
        LOGE("APE GetData failed: %d", result);
        return -1;
    }
    const int64_t bytes = retrieved * ctx->blockAlign;
    if (bytes > 0x7FFFFFFF) return -1;
    return static_cast<jint>(bytes);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_antoxa78_bitperfectplayer_ApeBridge_nativeSeek(
    JNIEnv *, jobject, jlong handle, jlong block) {
    ApeCtx *ctx = handleToCtx(handle);
    if (!ctx || !ctx->decoder) return -1;
    const int result = ctx->decoder->Seek(block);
    if (result != APE_ERROR_SUCCESS) LOGE("APE Seek(%lld) failed: %d",
                                          static_cast<long long>(block), result);
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_com_antoxa78_bitperfectplayer_ApeBridge_nativeClose(JNIEnv *env, jobject, jlong handle) {
    destroyCtx(env, handleToCtx(handle));
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_antoxa78_bitperfectplayer_ApeBridge_nativeReadCoverArt(
    JNIEnv *env, jobject, jlong handle) {
    ApeCtx *ctx = handleToCtx(handle);
    if (!ctx || !ctx->decoder) return nullptr;
    APE::IAPETag *tag = ctx->decoder->GetTag();
    if (!tag) return nullptr;
    try {
        APE::IAPETagField *field = tag->GetTagField(L"Cover Art (front)");
        if (!field) return nullptr;
        const int size = field->GetFieldValueSize();
        const char *value = field->GetFieldValue();
        if (!value || size <= 1) return nullptr;

        // APEv2 binary cover art is [extension bytes][NUL][image bytes].
        int offset = 0;
        while (offset < size && value[offset] != 0) offset++;
        if (offset >= size - 1) return nullptr;
        offset++;
        const int bytes = size - offset;
        if (bytes <= 0 || bytes > 8 * 1024 * 1024) return nullptr;

        jbyteArray result = env->NewByteArray(bytes);
        if (result) {
            env->SetByteArrayRegion(result, 0, bytes,
                                    reinterpret_cast<const jbyte *>(value + offset));
        }
        return result;
    } catch (...) {
        LOGE("APE cover-art read failed");
        return nullptr;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_antoxa78_bitperfectplayer_ApeBridge_nativeReadTags(JNIEnv *env, jobject, jlong handle) {
    ApeCtx *ctx = handleToCtx(handle);
    if (!ctx || !ctx->decoder) return env->NewStringUTF("{}");

    APE::IAPETag *tag = ctx->decoder->GetTag();
    if (!tag) return env->NewStringUTF("{}");

    try {
        std::string json = "{";
        bool first = true;
        auto add = [&](const char *key, const APE::str_utfn *field) {
            const std::string value = tagField(tag, field);
            if (value.empty()) return;
            if (!first) json += ',';
            first = false;
            json += '"';
            json += key;
            json += "\":\"";
            json += value;
            json += '"';
        };

        add("title", L"Title");
        add("artist", L"Artist");
        add("album", L"Album");
        add("albumArtist", L"Album Artist");
        add("genre", L"Genre");
        add("year", L"Year");
        add("comment", L"Comment");

        const int track = tag->GetFieldNumber(L"Track", -1);
        if (track > 0) {
            if (!first) json += ',';
            first = false;
            json += "\"track\":";
            json += std::to_string(track);
        }
        const int disc = tag->GetFieldNumber(L"Disc", -1);
        if (disc > 0) {
            if (!first) json += ',';
            first = false;
            json += "\"disc\":";
            json += std::to_string(disc);
        }

        json += '}';
        return env->NewStringUTF(json.c_str());
    } catch (...) {
        LOGE("APE tag read failed");
        return env->NewStringUTF("{}");
    }
}
