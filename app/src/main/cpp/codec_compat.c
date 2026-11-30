#include "codec_compat.h"

#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <media/NdkMediaCodec.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>

static atomic_bool prefer_software;
static pthread_once_t resolve_once = PTHREAD_ONCE_INIT;
static AMediaCodec *(*create_by_type)(const char *);
static AMediaCodec *(*create_by_name)(const char *);
static ssize_t (*dequeue_input)(AMediaCodec *, int64_t);

struct decoder_names {
    char **names;
    size_t count;
};

static struct decoder_names software_avc, software_hevc;
static pthread_mutex_t names_lock = PTHREAD_MUTEX_INITIALIZER;
static bool names_loaded;

static struct decoder_names copy_names(JNIEnv *env, jobjectArray names)
{
    struct decoder_names result = {0};
    if (!names) return result;
    jsize count = (*env)->GetArrayLength(env, names);
    if (count == 0) return result;
    result.names = calloc((size_t) count, sizeof(*result.names));
    if (!result.names) return result;
    for (jsize i = 0; i < count; i++) {
        jstring name = (*env)->GetObjectArrayElement(env, names, i);
        if ((*env)->ExceptionCheck(env)) break;
        if (!name) continue;
        const char *utf8 = (*env)->GetStringUTFChars(env, name, NULL);
        if (utf8) {
            char *copy = strdup(utf8);
            if (copy) result.names[result.count++] = copy;
            (*env)->ReleaseStringUTFChars(env, name, utf8);
        }
        (*env)->DeleteLocalRef(env, name);
        if ((*env)->ExceptionCheck(env)) break;
    }
    return result;
}

JNIEXPORT void JNICALL
Java_parsec_bindings_Parsec_setSoftwareDecoderNames(JNIEnv *env, jclass unused,
        jobjectArray avc, jobjectArray hevc)
{
    (void) unused;
    pthread_mutex_lock(&names_lock);
    if (!names_loaded) {
        software_avc = copy_names(env, avc);
        if (!(*env)->ExceptionCheck(env)) software_hevc = copy_names(env, hevc);
        names_loaded = true;
    }
    pthread_mutex_unlock(&names_lock);
}

void parsec_codec_prefer_software(bool enabled)
{
    atomic_store(&prefer_software, enabled);
}

static void resolve_mediandk(void)
{
    void *media = dlopen("libmediandk.so", RTLD_NOW | RTLD_LOCAL);
    if (!media) return;
    create_by_type = dlsym(media, "AMediaCodec_createDecoderByType");
    create_by_name = dlsym(media, "AMediaCodec_createCodecByName");
    dequeue_input = dlsym(media, "AMediaCodec_dequeueInputBuffer");
}

static bool called_by_parsec(void *address)
{
    Dl_info info;
    if (!dladdr(address, &info) || !info.dli_fname) return false;
    const char *slash = strrchr(info.dli_fname, '/');
    return strcmp(slash ? slash + 1 : info.dli_fname, "libparsec.so") == 0;
}

static AMediaCodec *try_software_decoder(const char *name)
{
    AMediaCodec *codec = create_by_name(name);
    if (codec) __android_log_print(ANDROID_LOG_INFO, "ParsecCodec", "Software decoder: %s", name);
    return codec;
}

AMediaCodec *AMediaCodec_createDecoderByType(const char *mime)
{
    pthread_once(&resolve_once, resolve_mediandk);
    if (mime && create_by_name && atomic_load(&prefer_software)
            && called_by_parsec(__builtin_extract_return_addr(__builtin_return_address(0)))) {
        const char *modern = NULL;
        const char *legacy = NULL;
        bool hevc = strcmp(mime, "video/hevc") == 0;
        if (hevc) {
            modern = "c2.android.hevc.decoder";
            legacy = "OMX.google.hevc.decoder";
        } else if (strcmp(mime, "video/avc") == 0) {
            modern = "c2.android.avc.decoder";
            legacy = "OMX.google.h264.decoder";
        }
        if (modern) {
            // The bundled SDK's decoderSoftware flag still calls createDecoderByType
            // on Android; that lets MediaCodec select the hardware decoder again.
            pthread_mutex_lock(&names_lock);
            struct decoder_names candidates = hevc ? software_hevc : software_avc;
            pthread_mutex_unlock(&names_lock);
            bool tried_modern = false;
            bool tried_legacy = false;
            for (size_t i = 0; i < candidates.count; i++) {
                const char *name = candidates.names[i];
                tried_modern |= strcmp(name, modern) == 0;
                tried_legacy |= strcmp(name, legacy) == 0;
                AMediaCodec *codec = try_software_decoder(name);
                if (codec) return codec;
            }
            AMediaCodec *codec = tried_modern ? NULL : try_software_decoder(modern);
            if (!codec && !tried_legacy) codec = try_software_decoder(legacy);
            if (codec) return codec;
            __android_log_print(ANDROID_LOG_WARN, "ParsecCodec", "No software decoder for %s; using Android default", mime);
        }
    }
    return create_by_type ? create_by_type(mime) : NULL;
}

ssize_t AMediaCodec_dequeueInputBuffer(AMediaCodec *codec, int64_t timeout_us)
{
    pthread_once(&resolve_once, resolve_mediandk);
    if (!dequeue_input) return AMEDIA_ERROR_UNKNOWN;

    // Give brief stalls a chance to recover. A timeout returns control to the
    // SDK, whose decoder error can be handled by the connection watchdog.
    bool bounded = timeout_us < 0
            && called_by_parsec(__builtin_extract_return_addr(__builtin_return_address(0)));
    ssize_t result = dequeue_input(codec, bounded ? 1000000 : timeout_us);
    if (bounded && result == AMEDIACODEC_INFO_TRY_AGAIN_LATER) {
        __android_log_print(ANDROID_LOG_WARN, "ParsecCodec", "No decoder input buffer after 1 second");
    }
    return result;
}
