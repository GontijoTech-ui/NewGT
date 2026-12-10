#include <jni.h>
#include <android/log.h>
#include <unistd.h>
#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cstdint>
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
    // Tokens que estão no KV cache (prompt + gerados). Permite reaproveitar o
    // prefixo (system prompt + ferramentas) entre chamadas do agente.
    std::vector<llama_token> cached;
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

// Chamado pelo ggml a cada nó do grafo, em threads de cálculo: só lê atômicos.
// Permite parar até um prompt longo no meio do llama_process.
bool abort_cb(void* data) {
    auto* h = static_cast<EngineHandle*>(data);
    return h->cancel_requested.load(std::memory_order_relaxed);
}

// Detecta se llama_model_params / llama_context_params tem o campo (varia entre
// versões do llama.cpp). Evita quebrar o build se o campo não existir.
template <class T>
auto set_use_mmap(T& p, bool v, int) -> decltype((void)(p.use_mmap = v), bool()) {
    p.use_mmap = v;
    return true;
}
template <class T>
bool set_use_mmap(T&, bool, long) { return false; }

template <class T>
auto set_use_mlock(T& p, bool v, int) -> decltype((void)(p.use_mlock = v), bool()) {
    p.use_mlock = v;
    return true;
}
template <class T>
bool set_use_mlock(T&, bool, long) { return false; }

// Mesma regra do PocketPal (resolveThreadDefault): conta só os núcleos rápidos,
// no máximo 80% dos núcleos; se não der para ler as frequências, usa a regra simples.
int detect_default_threads() {
    const int cores = static_cast<int>(sysconf(_SC_NPROCESSORS_CONF));
    if (cores <= 0) return 4;
    const int legacy = cores <= 4 ? cores : static_cast<int>(cores * 0.8);

    std::vector<long> freqs;
    for (int i = 0; i < cores; ++i) {
        char path[96];
        snprintf(path, sizeof(path),
                 "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", i);
        FILE* f = fopen(path, "r");
        if (!f) return legacy;
        long khz = 0;
        if (fscanf(f, "%ld", &khz) != 1 || khz <= 0) {
            fclose(f);
            return legacy;
        }
        fclose(f);
        freqs.push_back(khz);
    }
    std::sort(freqs.begin(), freqs.end(), std::greater<long>());
    int fast = 0;
    for (long fq : freqs) {
        if (fq * 4 >= freqs[0] * 3) ++fast;
    }
    if (fast < 4) return legacy;
    return std::min(fast, legacy);
}

void reset_cache_locked(EngineHandle* handle) {
    handle->cached.clear();
    if (handle->ctx) {
        llama_memory_t mem = llama_get_memory(handle->ctx);
        if (mem) llama_memory_clear(mem, true);
    }
}

void free_handle_locked(EngineHandle* handle) {
    if (!handle) return;
    handle->cached.clear();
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

// UTF-8 -> jstring sem NewStringUTF. NewStringUTF espera "modified UTF-8": emoji
// (4 bytes) ou um caractere cortado no fim da geração derrubam o app com CheckJNI.
// Aqui convertemos para UTF-16 (com surrogates), descartamos o fim incompleto e
// trocamos bytes inválidos por U+FFFD.
jstring make_jstring(JNIEnv* env, const std::string& s) {
    std::u16string out;
    out.reserve(s.size());
    const size_t n = s.size();
    size_t i = 0;
    while (i < n) {
        const unsigned char c = static_cast<unsigned char>(s[i]);
        uint32_t cp;
        size_t len;
        if (c < 0x80)             { cp = c;        len = 1; }
        else if ((c >> 5) == 0x6) { cp = c & 0x1F; len = 2; }
        else if ((c >> 4) == 0xE) { cp = c & 0x0F; len = 3; }
        else if ((c >> 3) == 0x1E){ cp = c & 0x07; len = 4; }
        else { out.push_back(0xFFFD); ++i; continue; }
        if (i + len > n) break;  // sequência incompleta no fim: descarta
        bool ok = true;
        for (size_t k = 1; k < len; ++k) {
            const unsigned char cc = static_cast<unsigned char>(s[i + k]);
            if ((cc & 0xC0) != 0x80) { ok = false; break; }
            cp = (cp << 6) | (cc & 0x3F);
        }
        if (!ok) { out.push_back(0xFFFD); ++i; continue; }
        i += len;
        if (cp >= 0x10000) {
            cp -= 0x10000;
            out.push_back(static_cast<char16_t>(0xD800 + (cp >> 10)));
            out.push_back(static_cast<char16_t>(0xDC00 + (cp & 0x3FF)));
        } else {
            out.push_back(static_cast<char16_t>(cp));
        }
    }
    return env->NewString(reinterpret_cast<const jchar*>(out.data()),
                          static_cast<jsize>(out.size()));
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

    handle->cancel_requested.store(true);  // se houver geração em andamento, ela para
    std::lock_guard<std::mutex> lock(handle->mtx);
    handle->cancel_requested.store(false);
    free_handle_locked(handle);

    llama_model_params model_params = llama_model_default_params();
    model_params.n_gpu_layers = 0;
    const bool mmap_set = set_use_mmap(model_params, useMmap == JNI_TRUE, 0);
    const bool mlock_set = set_use_mlock(model_params, useMlock == JNI_TRUE, 0);
    LOGI("use_mmap=%d (aplicado=%d), use_mlock=%d (aplicado=%d)",
         (int)useMmap, (int)mmap_set, (int)useMlock, (int)mlock_set);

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
    // nThreads <= 0 => automático (núcleos rápidos). Passe 0 do Kotlin.
    int safeThreads = nThreads > 0 ? std::min(static_cast<int>(nThreads), 8)
                                   : detect_default_threads();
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

    llama_set_abort_callback(ctx, abort_cb, handle);

    handle->model = model;
    handle->ctx = ctx;
    handle->vocab = llama_model_get_vocab(model);
    handle->n_ctx = safeCtx;
    handle->n_threads = safeThreads;
    handle->n_batch = safeBatch;
    handle->cached.clear();

    LOGI("Modelo carregado com sucesso (n_ctx=%d, n_threads=%d, n_batch=%d)",
         safeCtx, safeThreads, safeBatch);
    // Confira aqui se aparece DOTPROD = 1 e MATMUL_INT8 = 1 (build com otimização ARM).
    LOGI("system_info: %s", llama_print_system_info());
    return JNI_TRUE;
}

// Geração (com ou sem gramática GBNF). grammar == nullptr => amostragem livre.
static jstring generate_impl(
        JNIEnv* env,
        EngineHandle* handle,
        jstring promptJ,
        jint maxTokens,
        jfloat temperature,
        const std::string* grammar) {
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

    // Antes: prompt >= n_ctx falhava em silêncio e devolvia "". Agora avisa no log.
    const int avail = handle->n_ctx - n_prompt_tokens - 1;
    if (avail <= 0) {
        LOGE("Prompt (%d tokens) nao cabe em n_ctx=%d. Reduza o prompt ou aumente o contexto.",
             n_prompt_tokens, handle->n_ctx);
        return env->NewStringUTF("");
    }
    int reserve_gen = maxTokens > 1 ? static_cast<int>(maxTokens) : 256;
    reserve_gen = std::min(reserve_gen, avail);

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

    // Reaproveita o prefixo já calculado no KV cache (system prompt, ferramentas,
    // histórico). Só processa o que mudou. Sempre deixa pelo menos 1 token para
    // decodificar, porque é dele que sai o logit da primeira amostra.
    llama_memory_t mem = llama_get_memory(handle->ctx);
    size_t common = 0;
    if (mem) {
        const size_t maxc = std::min(handle->cached.size(), prompt_tokens.size());
        while (common < maxc && handle->cached[common] == prompt_tokens[common]) ++common;
        if (common >= prompt_tokens.size()) common = prompt_tokens.size() - 1;
        if (common > 0 &&
            !llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(common), -1)) {
            common = 0;  // o modelo não suporta remoção parcial: recomeça do zero
        }
        if (common == 0) {
            llama_memory_clear(mem, true);
        }
    }
    handle->cached.resize(common);
    LOGI("Prompt: %zu tokens, reaproveitados do cache: %zu", prompt_tokens.size(), common);

    llama_batch_ext* batch = llama_batch_ext_init(handle->ctx);
    if (!batch) {
        LOGE("Falha ao inicializar llama_batch_ext");
        reset_cache_locked(handle);
        return env->NewStringUTF("");
    }

    llama_pos n_pos = static_cast<llama_pos>(common);
    int processed = static_cast<int>(common);
    while (processed < static_cast<int>(prompt_tokens.size())) {
        if (handle->cancel_requested.load()) {
            llama_batch_ext_free(batch);
            reset_cache_locked(handle);
            return env->NewStringUTF("");
        }
        int chunk = std::min(handle->n_batch, static_cast<int>(prompt_tokens.size()) - processed);
        fill_batch_ext(batch, prompt_tokens.data() + processed, chunk, n_pos, true);
        if (llama_process(handle->ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
            // Falha ou abort no meio do decode: o KV cache fica inconsistente, limpa tudo.
            if (!handle->cancel_requested.load()) {
                LOGE("Falha em llama_process durante prompt");
            }
            llama_batch_ext_free(batch);
            reset_cache_locked(handle);
            return env->NewStringUTF("");
        }
        handle->cached.insert(handle->cached.end(),
                              prompt_tokens.begin() + processed,
                              prompt_tokens.begin() + processed + chunk);
        n_pos += chunk;
        processed += chunk;
    }

    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    llama_sampler* smpl = llama_sampler_chain_init(sparams);
    if (grammar) {
        // A gramática vai primeiro: mascara tudo que não pode vir agora. O llama_sampler_sample
        // já avança o estado dela a cada token aceito. Terminada a gramática, só resta EOG.
        llama_sampler* g = llama_sampler_init_grammar(handle->vocab, grammar->c_str(), "root");
        if (!g) {
            LOGE("Gramática GBNF inválida");
            llama_sampler_free(smpl);
            llama_batch_ext_free(batch);
            return env->NewStringUTF("");
        }
        llama_sampler_chain_add(smpl, g);
    }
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
            if (!handle->cancel_requested.load()) {
                LOGE("Falha em llama_process durante geração");
            }
            reset_cache_locked(handle);  // estado incerto: não reaproveitar
            break;
        }
        handle->cached.push_back(new_token_id);
        n_pos += 1;
    }

    llama_batch_ext_free(batch);
    llama_sampler_free(smpl);
    return make_jstring(env, output);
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
    return generate_impl(env, reinterpret_cast<EngineHandle*>(handlePtr), promptJ,
                         maxTokens, temperature, nullptr);
}

JNIEXPORT jstring JNICALL
Java_com_gtstore_LocalAIEngine_nativeGenerateConstrained(
        JNIEnv* env,
        jobject thiz,
        jlong handlePtr,
        jstring promptJ,
        jstring grammarJ,
        jint maxTokens,
        jfloat temperature) {
    (void)thiz;
    if (!grammarJ) {
        return env->NewStringUTF("");
    }
    const char* g = env->GetStringUTFChars(grammarJ, nullptr);
    if (!g) {
        return env->NewStringUTF("");
    }
    std::string grammar(g);
    env->ReleaseStringUTFChars(grammarJ, g);
    return generate_impl(env, reinterpret_cast<EngineHandle*>(handlePtr), promptJ,
                         maxTokens, temperature, &grammar);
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
    handle->cancel_requested.store(true);  // não espera a geração terminar sozinha
    std::lock_guard<std::mutex> lock(handle->mtx);
    free_handle_locked(handle);
    handle->cancel_requested.store(false);
}

JNIEXPORT void JNICALL
Java_com_gtstore_LocalAIEngine_nativeDestroyHandle(JNIEnv* env, jobject thiz, jlong handlePtr) {
    (void)env;
    (void)thiz;
    auto* handle = reinterpret_cast<EngineHandle*>(handlePtr);
    if (!handle) return;
    handle->cancel_requested.store(true);
    {
        std::lock_guard<std::mutex> lock(handle->mtx);
        free_handle_locked(handle);
    }
    delete handle;
}

} // extern "C"
