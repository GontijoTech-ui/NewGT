#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"
#include "ggml-backend.h"

#define TAG "GTStoreLlamaJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

struct EngineHandle {
    std::mutex mtx;
    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    const llama_vocab* vocab = nullptr;
    int n_ctx = 2048;
    int n_threads = 4;
    int n_batch = 256;
    std::atomic<bool> cancel_requested{false};
};

static std::mutex g_init_mutex;
static bool g_backend_initialized = false;

// Redireciona os logs internos do llama.cpp/ggml para o logcat (tag "llama.cpp").
void llama_log_cb(ggml_log_level level, const char* text, void* /*user*/) {
    int prio = level == GGML_LOG_LEVEL_ERROR ? ANDROID_LOG_ERROR
             : level == GGML_LOG_LEVEL_WARN  ? ANDROID_LOG_WARN
                                             : ANDROID_LOG_INFO;
    __android_log_print(prio, "llama.cpp", "%s", text);
}

void ensure_backend_init() {
    std::lock_guard<std::mutex> lock(g_init_mutex);
    if (!g_backend_initialized) {
        llama_log_set(llama_log_cb, nullptr);
        ggml_backend_load_all();
        llama_backend_init();
        g_backend_initialized = true;
    }
}

void free_handle_locked(EngineHandle* handle) {
    if (!handle) return;
    if (handle->ctx) {
        llama_free(handle->ctx);
        handle->ctx = nullptr;
    }
    if (handle->model) {
        llama_model_free(handle->model);
        handle->model = nullptr;
    }
    handle->vocab = nullptr;
}

void fill_batch_ext(
    llama_batch_ext* batch,
    const llama_token* tokens,
    int32_t n_tokens,
    llama_pos pos_0,
    bool logits_last_only
) {
    llama_batch_ext_clear(batch);
    for (int32_t i = 0; i < n_tokens; ++i) {
        const int32_t idx = llama_batch_ext_add_token(batch, 0, tokens[i]);
        const llama_pos pos = pos_0 + i;
        llama_batch_ext_set_pos(batch, idx, &pos);
        const bool out_logits = logits_last_only ? (i == n_tokens - 1) : true;
        llama_batch_ext_set_output_logits(batch, idx, out_logits);
    }
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_gtstore_LocalAIEngine_nativeCreateHandle(JNIEnv* env, jobject thiz) {
    (void)env;
    (void)thiz;
    ensure_backend_init();
    auto* handle = new EngineHandle();
    return reinterpret_cast<jlong>(handle);
}

JNIEXPORT jboolean JNICALL
Java_com_gtstore_LocalAIEngine_nativeLoadModel(
        JNIEnv* env,
        jobject thiz,
        jlong handlePtr,
        jstring modelPathJ,
        jint nCtx,
        jint nThreads,
        jint nBatch,
        jboolean useMmap,
        jboolean useMlock) {
    (void)thiz;

    auto* handle = reinterpret_cast<EngineHandle*>(handlePtr);
    if (!handle || !modelPathJ) {
        LOGE("Handle ou modelPath nulo");
        return JNI_FALSE;
    }

    const char* pathChars = env->GetStringUTFChars(modelPathJ, nullptr);
    if (!pathChars) {
        LOGE("Falha ao converter modelPath para UTF-8");
        return JNI_FALSE;
    }
    std::string modelPath(pathChars);
    env->ReleaseStringUTFChars(modelPathJ, pathChars);

    std::lock_guard<std::mutex> lock(handle->mtx);
    handle->cancel_requested.store(false);
    free_handle_locked(handle);

    llama_model_params model_params = llama_model_default_params();
    model_params.n_gpu_layers = 0;
    // Esta versao do llama.cpp nao expoe use_mmap/use_mlock em llama_model_params;
    // os parametros useMmap/useMlock do Kotlin sao mantidos na assinatura, mas ignorados.
    (void)useMmap;
    (void)useMlock;

    LOGI("Carregando GGUF em: %s", modelPath.c_str());

    // Diagnóstico: o código nativo consegue abrir e ler o arquivo?
    {
        FILE* f = fopen(modelPath.c_str(), "rb");
        if (!f) {
            LOGE("fopen falhou: %s (errno=%d). O arquivo nao e acessivel pelo codigo nativo.",
                 strerror(errno), errno);
            return JNI_FALSE;
        }
        char magic[4] = {0, 0, 0, 0};
        size_t n = fread(magic, 1, 4, f);
        fclose(f);
        if (n != 4 || memcmp(magic, "GGUF", 4) != 0) {
            LOGE("Arquivo nao parece GGUF (lidos=%zu bytes, magic=%02x%02x%02x%02x)",
                 n, (unsigned char)magic[0], (unsigned char)magic[1],
                 (unsigned char)magic[2], (unsigned char)magic[3]);
            return JNI_FALSE;
        }
        LOGI("fopen OK e magic GGUF valido");
    }

    llama_model* model = llama_model_load_from_file(modelPath.c_str(), model_params);
    if (!model) {
        LOGE("Falha em llama_model_load_from_file para: %s", modelPath.c_str());
        return JNI_FALSE;
    }

    int safeCtx = nCtx > 128 ? std::min(static_cast<int>(nCtx), 4096) : 1024;
    int safeThreads = nThreads > 0 ? std::min(static_cast<int>(nThreads), 8) : 4;
    int safeBatch = nBatch > 16 ? std::min(static_cast<int>(nBatch), 512) : 128;

    llama_context_params ctx_params = llama_context_default_params();
    ctx_params.n_ctx = static_cast<uint32_t>(safeCtx);
    ctx_params.n_batch = static_cast<uint32_t>(safeBatch);
    ctx_params.n_ubatch = static_cast<uint32_t>(safeBatch);
    ctx_params.n_threads = safeThreads;
    ctx_params.n_threads_batch = safeThreads;

    llama_context* ctx = llama_init_from_model(model, ctx_params);
    if (!ctx && safeCtx > 512) {
        LOGW("Falha ao criar contexto com n_ctx=%d; tentando reduzir para 512", safeCtx);
        safeCtx = 512;
        safeBatch = std::min(safeBatch, 128);
        ctx_params.n_ctx = static_cast<uint32_t>(safeCtx);
        ctx_params.n_batch = static_cast<uint32_t>(safeBatch);
        ctx_params.n_ubatch = static_cast<uint32_t>(safeBatch);
        ctx = llama_init_from_model(model, ctx_params);
    }

    if (!ctx) {
        LOGE("Falha em llama_init_from_model (n_ctx=%d, n_batch=%d)", safeCtx, safeBatch);
        llama_model_free(model);
        return JNI_FALSE;
    }

    handle->model = model;
    handle->ctx = ctx;
    handle->vocab = llama_model_get_vocab(model);
    handle->n_ctx = safeCtx;
    handle->n_threads = safeThreads;
    handle->n_batch = safeBatch;

    LOGI("Modelo carregado com sucesso (n_ctx=%d, n_threads=%d, n_batch=%d)",
         safeCtx, safeThreads, safeBatch);
    return JNI_TRUE;
}

JNIEXPORT jstring JNICALL
Java_com_gtstore_LocalAIEngine_nativeGenerate(
        JNIEnv* env,
        jobject thiz,
        jlong handlePtr,
        jstring promptJ,
        jint maxTokens,
        jfloat temperature) {
    (void)thiz;
    auto* handle = reinterpret_cast<EngineHandle*>(handlePtr);
    if (!handle || !promptJ) {
        return env->NewStringUTF("");
    }

    const char* promptChars = env->GetStringUTFChars(promptJ, nullptr);
    if (!promptChars) {
        return env->NewStringUTF("");
    }
    std::string prompt(promptChars);
    env->ReleaseStringUTFChars(promptJ, promptChars);

    std::lock_guard<std::mutex> lock(handle->mtx);
    if (!handle->model || !handle->ctx || !handle->vocab) {
        return env->NewStringUTF("");
    }

    handle->cancel_requested.store(false);

    const bool is_first = true;
    int n_prompt_tokens = -llama_tokenize(
        handle->vocab,
        prompt.c_str(),
        static_cast<int32_t>(prompt.size()),
        nullptr,
        0,
        is_first,
        true
    );

    if (n_prompt_tokens <= 0) {
        return env->NewStringUTF("");
    }

    int reserve_gen = maxTokens > 1 ? static_cast<int>(maxTokens) : 256;
    if (n_prompt_tokens + reserve_gen >= handle->n_ctx) {
        reserve_gen = std::max(32, handle->n_ctx - n_prompt_tokens - 16);
    }
    if (reserve_gen <= 0) {
        return env->NewStringUTF("");
    }

    std::vector<llama_token> prompt_tokens(static_cast<size_t>(n_prompt_tokens));
    int actual_tokens = llama_tokenize(
        handle->vocab,
        prompt.c_str(),
        static_cast<int32_t>(prompt.size()),
        prompt_tokens.data(),
        n_prompt_tokens,
        is_first,
        true
    );
    if (actual_tokens <= 0) {
        return env->NewStringUTF("");
    }
    prompt_tokens.resize(static_cast<size_t>(actual_tokens));

    llama_memory_t mem = llama_get_memory(handle->ctx);
    if (mem) {
        llama_memory_clear(mem, true);
    }

    llama_batch_ext* batch = llama_batch_ext_init(handle->ctx);
    if (!batch) {
        LOGE("Falha ao inicializar llama_batch_ext");
        return env->NewStringUTF("");
    }

    llama_pos n_pos = 0;
    int processed = 0;
    while (processed < static_cast<int>(prompt_tokens.size())) {
        if (handle->cancel_requested.load()) {
            llama_batch_ext_free(batch);
            return env->NewStringUTF("");
        }
        int chunk = std::min(handle->n_batch, static_cast<int>(prompt_tokens.size()) - processed);
        fill_batch_ext(batch, prompt_tokens.data() + processed, chunk, n_pos, true);
        if (llama_process(handle->ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
            LOGE("Falha em llama_process durante prompt");
            llama_batch_ext_free(batch);
            return env->NewStringUTF("");
        }
        n_pos += chunk;
        processed += chunk;
    }

    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    llama_sampler* smpl = llama_sampler_chain_init(sparams);
    if (temperature <= 0.01f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
        llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.9f, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
    }

    std::string output;
    output.reserve(static_cast<size_t>(reserve_gen) * 4);

    for (int i = 0; i < reserve_gen; ++i) {
        if (handle->cancel_requested.load()) {
            break;
        }

        llama_token new_token_id = llama_sampler_sample(smpl, handle->ctx, -1);
        if (llama_vocab_is_eog(handle->vocab, new_token_id)) {
            break;
        }

        char piece[256];
        int n_chars = llama_token_to_piece(
            handle->vocab,
            new_token_id,
            piece,
            static_cast<int32_t>(sizeof(piece)),
            0,
            true
        );
        if (n_chars > 0) {
            output.append(piece, static_cast<size_t>(n_chars));
        }

        fill_batch_ext(batch, &new_token_id, 1, n_pos, true);
        if (llama_process(handle->ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
            LOGE("Falha em llama_process durante geração");
            break;
        }
        n_pos += 1;
    }

    llama_batch_ext_free(batch);
    llama_sampler_free(smpl);
    return env->NewStringUTF(output.c_str());
}

JNIEXPORT void JNICALL
Java_com_gtstore_LocalAIEngine_nativeCancelGeneration(JNIEnv* env, jobject thiz, jlong handlePtr) {
    (void)env;
    (void)thiz;
    auto* handle = reinterpret_cast<EngineHandle*>(handlePtr);
    if (handle) {
        handle->cancel_requested.store(true);
    }
}

JNIEXPORT void JNICALL
Java_com_gtstore_LocalAIEngine_nativeUnloadModel(JNIEnv* env, jobject thiz, jlong handlePtr) {
    (void)env;
    (void)thiz;
    auto* handle = reinterpret_cast<EngineHandle*>(handlePtr);
    if (!handle) return;
    std::lock_guard<std::mutex> lock(handle->mtx);
    free_handle_locked(handle);
}

JNIEXPORT void JNICALL
Java_com_gtstore_LocalAIEngine_nativeDestroyHandle(JNIEnv* env, jobject thiz, jlong handlePtr) {
    (void)env;
    (void)thiz;
    auto* handle = reinterpret_cast<EngineHandle*>(handlePtr);
    if (!handle) return;
    {
        std::lock_guard<std::mutex> lock(handle->mtx);
        free_handle_locked(handle);
    }
    delete handle;
}

} // extern "C"
