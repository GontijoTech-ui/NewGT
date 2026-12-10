#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cerrno>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <sstream>
#include <string>
#include <vector>

#include "llama.h"
#include "ggml-backend.h"

#define TAG "GTStoreLlamaJNI"
#define LOGI(...) emit_log("I", TAG, __VA_ARGS__)
#define LOGW(...) emit_log("W", TAG, __VA_ARGS__)
#define LOGE(...) emit_log("E", TAG, __VA_ARGS__)

namespace {

struct EngineHandle {
    std::mutex mtx;
    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    const llama_vocab* vocab = nullptr;
    int n_ctx = 2048;
    int n_threads = 4;
    int n_batch = 256;
    std::vector<llama_token> last_tokens;
    std::atomic<bool> cancel_requested{false};
};

static std::mutex g_init_mutex;
static bool g_backend_initialized = false;

static std::mutex g_log_mutex;
static std::string g_log_buffer;
static constexpr size_t kMaxLogBufferBytes = 256 * 1024;

void append_log_line(const char* prio_str, const char* tag, const std::string& msg) {
    int prio = ANDROID_LOG_INFO;
    if (strcmp(prio_str, "E") == 0) prio = ANDROID_LOG_ERROR;
    else if (strcmp(prio_str, "W") == 0) prio = ANDROID_LOG_WARN;

    __android_log_print(prio, tag, "%s", msg.c_str());

    std::lock_guard<std::mutex> lock(g_log_mutex);
    if (g_log_buffer.size() + msg.size() + 32 > kMaxLogBufferBytes) {
        size_t drop = g_log_buffer.size() / 2;
        g_log_buffer.erase(0, drop);
    }
    g_log_buffer.append("[");
    g_log_buffer.append(tag);
    g_log_buffer.append("/");
    g_log_buffer.append(prio_str);
    g_log_buffer.append("] ");
    g_log_buffer.append(msg);
    if (g_log_buffer.empty() || g_log_buffer.back() != '\n') {
        g_log_buffer.push_back('\n');
    }
}

void emit_log(const char* prio_str, const char* tag, const char* fmt, ...) {
    char buf[1024];
    va_list args;
    va_start(args, fmt);
    vsnprintf(buf, sizeof(buf), fmt, args);
    va_end(args);
    append_log_line(prio_str, tag, std::string(buf));
}

std::string drain_log_buffer() {
    std::lock_guard<std::mutex> lock(g_log_mutex);
    std::string out;
    out.swap(g_log_buffer);
    return out;
}

long long elapsed_ms(const std::chrono::steady_clock::time_point& start) {
    return static_cast<long long>(
        std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now() - start
        ).count()
    );
}

jstring std_string_to_jstring(JNIEnv* env, const std::string& str) {
    if (str.empty()) {
        return env->NewStringUTF("");
    }
    jbyteArray bytes = env->NewByteArray(static_cast<jsize>(str.size()));
    if (!bytes) {
        return env->NewStringUTF("");
    }
    env->SetByteArrayRegion(
        bytes,
        0,
        static_cast<jsize>(str.size()),
        reinterpret_cast<const jbyte*>(str.data())
    );
    jclass strClass = env->FindClass("java/lang/String");
    jmethodID ctor = env->GetMethodID(strClass, "<init>", "([BLjava/lang/String;)V");
    jstring charset = env->NewStringUTF("UTF-8");
    jstring result = static_cast<jstring>(env->NewObject(strClass, ctor, bytes, charset));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        result = nullptr;
    }
    env->DeleteLocalRef(charset);
    env->DeleteLocalRef(strClass);
    env->DeleteLocalRef(bytes);
    return result ? result : env->NewStringUTF("");
}

void llama_log_cb(ggml_log_level level, const char* text, void* /*user*/) {
    if (!text) return;
    if (level != GGML_LOG_LEVEL_ERROR && level != GGML_LOG_LEVEL_WARN) {
        return;
    }
    const char* prio = (level == GGML_LOG_LEVEL_ERROR) ? "E" : "W";
    std::string trimmed(text);
    while (!trimmed.empty() && (trimmed.back() == '\n' || trimmed.back() == '\r')) {
        trimmed.pop_back();
    }
    if (!trimmed.empty()) {
        append_log_line(prio, "llama.cpp", trimmed);
    }
}

void ensure_backend_init() {
    std::lock_guard<std::mutex> lock(g_init_mutex);
    if (!g_backend_initialized) {
        llama_log_set(llama_log_cb, nullptr);
        llama_backend_init();
        if (ggml_backend_reg_count() == 0) {
            ggml_backend_load_all();
        }
        g_backend_initialized = true;
    }
}

void free_handle_locked(EngineHandle* handle) {
    if (!handle) return;
    handle->last_tokens.clear();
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
        if (idx < 0) continue;
        const llama_pos pos = pos_0 + i;
        llama_batch_ext_set_pos(batch, idx, &pos);
        const bool out_logits = logits_last_only ? (i == n_tokens - 1) : true;
        llama_batch_ext_set_output_logits(batch, idx, out_logits);
    }
}

llama_sampler* build_sampler(
    const llama_vocab* vocab,
    float temperature,
    const char* grammar_str
) {
    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    llama_sampler* smpl = llama_sampler_chain_init(sparams);
    if (!smpl) return nullptr;

    if (grammar_str && grammar_str[0] != '\0') {
        llama_sampler* grammar_smpl = llama_sampler_init_grammar(
            vocab,
            grammar_str,
            "root"
        );
        if (grammar_smpl) {
            llama_sampler_chain_add(smpl, grammar_smpl);
        } else {
            LOGW("build_sampler: falha ao inicializar gramatica GBNF, seguindo sem gramatica");
        }
    }

    if (temperature <= 0.01f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
        llama_sampler_chain_add(smpl, llama_sampler_init_min_p(0.05f, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.9f, 1));
        if (vocab) {
            llama_sampler_chain_add(
                smpl,
                llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 64, 1.12f, 0.0f, 0.0f)
            );
        }
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
    }
    return smpl;
}

std::string run_generation_core(
    EngineHandle* handle,
    const std::string& prompt,
    int maxTokens,
    float temperature,
    const char* grammar_str
) {
    const auto t_start = std::chrono::steady_clock::now();
    LOGI("run_gen: entrada handle=%p (prompt_bytes=%zu, maxTokens=%d, temp=%.2f, grammar=%s)",
         static_cast<void*>(handle),
         prompt.size(),
         maxTokens,
         static_cast<double>(temperature),
         (grammar_str && grammar_str[0] != '\0') ? "sim" : "nao");

    if (!handle) {
        LOGE("run_gen: handle nulo");
        return "";
    }

    const auto t_lock_req = std::chrono::steady_clock::now();
    std::lock_guard<std::mutex> lock(handle->mtx);
    const long long lock_wait_ms = elapsed_ms(t_lock_req);
    LOGI("run_gen: mutex adquirido em %lld ms (total=%lld ms)", lock_wait_ms, elapsed_ms(t_start));

    if (!handle->model || !handle->ctx || !handle->vocab) {
        LOGE("run_gen: estado invalido (model=%p, ctx=%p, vocab=%p)",
             static_cast<void*>(handle->model),
             static_cast<void*>(handle->ctx),
             static_cast<const void*>(handle->vocab));
        return "";
    }

    handle->cancel_requested.store(false);

    // 1. Tokenização
    const auto t_tok_start = std::chrono::steady_clock::now();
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
    LOGI("run_gen[TOKENIZE]: contagem=%d em %lld ms", n_prompt_tokens, elapsed_ms(t_tok_start));
    if (n_prompt_tokens <= 0) {
        LOGE("run_gen[TOKENIZE]: falha na contagem de tokens");
        return "";
    }

    const int requested_gen = maxTokens > 1 ? maxTokens : 256;
    const int available_ctx = handle->n_ctx - n_prompt_tokens - 4;
    if (available_ctx <= 0) {
        LOGE("run_gen[TOKENIZE]: sem espaco no contexto (prompt_tokens=%d, n_ctx=%d)",
             n_prompt_tokens, handle->n_ctx);
        return "";
    }
    const int reserve_gen = std::min(requested_gen, available_ctx);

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
    const long long tok_ms = elapsed_ms(t_tok_start);
    if (actual_tokens <= 0) {
        LOGE("run_gen[TOKENIZE]: falha ao extrair tokens em %lld ms", tok_ms);
        return "";
    }
    prompt_tokens.resize(static_cast<size_t>(actual_tokens));
    LOGI("run_gen[TOKENIZE]: concluido em %lld ms (tokens=%d, reserve_gen=%d, n_ctx=%d, n_batch=%d, thr=%d)",
         tok_ms, actual_tokens, reserve_gen, handle->n_ctx, handle->n_batch, handle->n_threads);

    // 2. Prefill com reuso de prefixo do KV cache
    const auto t_prefill_start = std::chrono::steady_clock::now();
    llama_memory_t mem = llama_get_memory(handle->ctx);

    int common_prefix = 0;
    const int max_shared = std::min(
        static_cast<int>(prompt_tokens.size()),
        static_cast<int>(handle->last_tokens.size())
    );
    while (common_prefix < max_shared &&
           prompt_tokens[static_cast<size_t>(common_prefix)] ==
           handle->last_tokens[static_cast<size_t>(common_prefix)]) {
        common_prefix++;
    }
    if (common_prefix == static_cast<int>(prompt_tokens.size()) && common_prefix > 0) {
        common_prefix--;
    }

    if (mem && common_prefix > 0) {
        if (llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(common_prefix), -1)) {
            handle->last_tokens.resize(static_cast<size_t>(common_prefix));
            LOGI("run_gen[PREFILL]: KV cache reaproveitado=%d/%d tokens",
                 common_prefix, actual_tokens);
        } else {
            llama_memory_clear(mem, true);
            handle->last_tokens.clear();
            common_prefix = 0;
        }
    } else {
        if (mem) {
            llama_memory_clear(mem, true);
        }
        handle->last_tokens.clear();
        common_prefix = 0;
    }

    llama_batch_ext* batch = llama_batch_ext_init(handle->ctx);
    if (!batch) {
        LOGE("run_gen[PREFILL]: falha em llama_batch_ext_init");
        if (mem) llama_memory_clear(mem, true);
        handle->last_tokens.clear();
        return "";
    }

    llama_pos n_pos = static_cast<llama_pos>(common_prefix);
    int processed = common_prefix;
    int chunk_idx = 0;
    while (processed < static_cast<int>(prompt_tokens.size())) {
        if (handle->cancel_requested.load()) {
            LOGW("run_gen[PREFILL]: cancelado no chunk=%d em %lld ms", chunk_idx, elapsed_ms(t_prefill_start));
            llama_batch_ext_free(batch);
            return "";
        }
        const auto t_chunk = std::chrono::steady_clock::now();
        int chunk = std::min(handle->n_batch, static_cast<int>(prompt_tokens.size()) - processed);
        fill_batch_ext(batch, prompt_tokens.data() + processed, chunk, n_pos, true);
        LOGI("run_gen[PREFILL]: iniciando chunk=%d (%d..%d/%d) pos=%d",
             chunk_idx, processed, processed + chunk, static_cast<int>(prompt_tokens.size()), static_cast<int>(n_pos));

        int rc = llama_process(handle->ctx, LLAMA_PROCESS_TYPE_DECODE, batch);
        const long long chunk_ms = elapsed_ms(t_chunk);
        if (rc != 0) {
            LOGE("run_gen[PREFILL]: ERRO llama_process rc=%d no chunk=%d apos %lld ms", rc, chunk_idx, chunk_ms);
            if (mem) llama_memory_clear(mem, true);
            handle->last_tokens.clear();
            llama_batch_ext_free(batch);
            return "";
        }
        handle->last_tokens.insert(
            handle->last_tokens.end(),
            prompt_tokens.begin() + processed,
            prompt_tokens.begin() + processed + chunk
        );
        LOGI("run_gen[PREFILL]: chunk=%d ok em %lld ms (%.1f tok/s)",
             chunk_idx, chunk_ms, chunk_ms > 0 ? (chunk * 1000.0) / static_cast<double>(chunk_ms) : 0.0);
        n_pos += chunk;
        processed += chunk;
        chunk_idx++;
    }
    const long long prefill_ms = elapsed_ms(t_prefill_start);
    LOGI("run_gen[PREFILL]: concluido em %lld ms (%d chunks, %d novos de %d tokens)",
         prefill_ms, chunk_idx, actual_tokens - common_prefix, actual_tokens);

    // 3. Geração
    auto resolve_special_token = [&](const char* tok_str) -> llama_token {
        llama_token tok = LLAMA_TOKEN_NULL;
        int n = llama_tokenize(
            handle->vocab,
            tok_str,
            static_cast<int32_t>(std::strlen(tok_str)),
            &tok,
            1,
            false,
            true
        );
        return (n == 1) ? tok : LLAMA_TOKEN_NULL;
    };
    const llama_token phi_end_tok = resolve_special_token("<|end|>");
    const llama_token phi_eot_tok = resolve_special_token("<|endoftext|>");
    const llama_token im_end_tok  = resolve_special_token("<|im_end|>");

    const auto t_gen_start = std::chrono::steady_clock::now();
    llama_sampler* smpl = build_sampler(handle->vocab, temperature, grammar_str);
    if (!smpl) {
        LOGE("run_gen[GERACAO]: falha ao criar sampler");
        llama_batch_ext_free(batch);
        return "";
    }

    std::string output;
    output.reserve(static_cast<size_t>(reserve_gen) * 4);
    int generated_count = 0;
    const char* stop_reason = "max_tokens";

    for (int i = 0; i < reserve_gen; ++i) {
        if (handle->cancel_requested.load()) {
            stop_reason = "cancelado";
            LOGW("run_gen[GERACAO]: cancelado no passo=%d apos %lld ms", i, elapsed_ms(t_gen_start));
            break;
        }

        const auto t_step = std::chrono::steady_clock::now();
        llama_token new_token_id = llama_sampler_sample(smpl, handle->ctx, -1);

        if (llama_vocab_is_eog(handle->vocab, new_token_id) ||
            (phi_end_tok != LLAMA_TOKEN_NULL && new_token_id == phi_end_tok) ||
            (phi_eot_tok != LLAMA_TOKEN_NULL && new_token_id == phi_eot_tok) ||
            (im_end_tok  != LLAMA_TOKEN_NULL && new_token_id == im_end_tok)) {
            stop_reason = "eog";
            LOGI("run_gen[GERACAO]: EOG no passo=%d (gerados=%d) em %lld ms",
                 i, generated_count, elapsed_ms(t_gen_start));
            break;
        }

        char piece[256];
        int n_chars = llama_token_to_piece(
            handle->vocab,
            new_token_id,
            piece,
            static_cast<int32_t>(sizeof(piece)),
            0,
            false
        );
        if (n_chars > 0) {
            output.append(piece, static_cast<size_t>(n_chars));
        } else if (n_chars < 0) {
            std::vector<char> big_piece(static_cast<size_t>(-n_chars));
            int n2 = llama_token_to_piece(
                handle->vocab,
                new_token_id,
                big_piece.data(),
                static_cast<int32_t>(big_piece.size()),
                0,
                false
            );
            if (n2 > 0) {
                output.append(big_piece.data(), static_cast<size_t>(n2));
            }
        }
        generated_count++;

        fill_batch_ext(batch, &new_token_id, 1, n_pos, true);
        n_pos += 1;

        int rc = llama_process(handle->ctx, LLAMA_PROCESS_TYPE_DECODE, batch);
        const long long step_ms = elapsed_ms(t_step);
        if (rc != 0) {
            stop_reason = "decode_error";
            LOGE("run_gen[GERACAO]: ERRO llama_process rc=%d no token=%d apos %lld ms",
                 rc, generated_count, step_ms);
            if (mem) llama_memory_clear(mem, true);
            handle->last_tokens.clear();
            break;
        }
        handle->last_tokens.push_back(new_token_id);

        if (generated_count == 1 || generated_count % 8 == 0 || generated_count == reserve_gen) {
            const long long gen_elapsed = elapsed_ms(t_gen_start);
            const double tps = gen_elapsed > 0 ? (generated_count * 1000.0) / static_cast<double>(gen_elapsed) : 0.0;
            LOGI("run_gen[GERACAO]: tokens=%d/%d (passo=%lld ms, total_gen=%lld ms, %.2f tok/s)",
                 generated_count, reserve_gen, step_ms, gen_elapsed, tps);
        }
    }

    const long long gen_ms = elapsed_ms(t_gen_start);
    llama_batch_ext_free(batch);
    llama_sampler_free(smpl);

    LOGI("run_gen[RESUMO]: motivo=%s | lock=%lld ms | tok=%lld ms | prefill=%lld ms | gen=%lld ms | total=%lld ms | tokens=%d | out_bytes=%zu",
         stop_reason, lock_wait_ms, tok_ms, prefill_ms, gen_ms, elapsed_ms(t_start), generated_count, output.size());
    return output;
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_gtstore_LocalAIEngine_nativeCreateHandle(JNIEnv* env, jobject thiz) {
    (void)env;
    (void)thiz;
    ensure_backend_init();
    auto* handle = new EngineHandle();
    LOGI("nativeCreateHandle -> %p", static_cast<void*>(handle));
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
    const auto t_start = std::chrono::steady_clock::now();

    auto* handle = reinterpret_cast<EngineHandle*>(handlePtr);
    if (!handle || !modelPathJ) {
        LOGE("nativeLoadModel: handle ou modelPath nulo");
        return JNI_FALSE;
    }

    const char* pathChars = env->GetStringUTFChars(modelPathJ, nullptr);
    if (!pathChars) {
        LOGE("nativeLoadModel: falha ao converter modelPath para UTF-8");
        return JNI_FALSE;
    }
    std::string modelPath(pathChars);
    env->ReleaseStringUTFChars(modelPathJ, pathChars);

    std::lock_guard<std::mutex> lock(handle->mtx);
    handle->cancel_requested.store(false);
    free_handle_locked(handle);

    llama_model_params model_params = llama_model_default_params();
    model_params.n_gpu_layers = 0;
    if (useMmap == JNI_TRUE) {
        model_params.load_mode = LLAMA_LOAD_MODE_MMAP;
    } else if (useMlock == JNI_TRUE) {
        model_params.load_mode = LLAMA_LOAD_MODE_MLOCK;
    } else {
        model_params.load_mode = LLAMA_LOAD_MODE_NONE;
    }

    LOGI("nativeLoadModel: carregando GGUF em %s (load_mode=%s)",
         modelPath.c_str(),
         llama_load_mode_name(model_params.load_mode));

    {
        FILE* f = fopen(modelPath.c_str(), "rb");
        if (!f) {
            LOGE("nativeLoadModel: fopen falhou: %s (errno=%d)", strerror(errno), errno);
            return JNI_FALSE;
        }
        char magic[4] = {0, 0, 0, 0};
        size_t n = fread(magic, 1, 4, f);
        fclose(f);
        if (n != 4 || memcmp(magic, "GGUF", 4) != 0) {
            LOGE("nativeLoadModel: arquivo nao parece GGUF (lidos=%zu bytes)", n);
            return JNI_FALSE;
        }
        LOGI("nativeLoadModel: fopen OK e magic GGUF valido");
    }

    const auto t_model = std::chrono::steady_clock::now();
    llama_model* model = llama_model_load_from_file(modelPath.c_str(), model_params);
    if (!model) {
        LOGE("nativeLoadModel: falha em llama_model_load_from_file apos %lld ms", elapsed_ms(t_model));
        return JNI_FALSE;
    }
    LOGI("nativeLoadModel: pesos carregados em %lld ms", elapsed_ms(t_model));

    int safeCtx = nCtx > 128 ? std::min(static_cast<int>(nCtx), 4096) : 1024;
    int safeThreads = nThreads > 0 ? std::min(static_cast<int>(nThreads), 8) : 4;
    int safeBatch = nBatch > 16 ? std::min(static_cast<int>(nBatch), 512) : 128;

    llama_context_params ctx_params = llama_context_default_params();
    ctx_params.n_ctx = static_cast<uint32_t>(safeCtx);
    ctx_params.n_batch = static_cast<uint32_t>(safeBatch);
    ctx_params.n_ubatch = static_cast<uint32_t>(safeBatch);
    ctx_params.n_threads = safeThreads;
    ctx_params.n_threads_batch = safeThreads;

    const auto t_ctx = std::chrono::steady_clock::now();
    llama_context* ctx = llama_init_from_model(model, ctx_params);
    if (!ctx && safeCtx > 512) {
        LOGW("nativeLoadModel: falha com n_ctx=%d; tentando reduzir para 512", safeCtx);
        safeCtx = 512;
        safeBatch = std::min(safeBatch, 128);
        ctx_params.n_ctx = static_cast<uint32_t>(safeCtx);
        ctx_params.n_batch = static_cast<uint32_t>(safeBatch);
        ctx_params.n_ubatch = static_cast<uint32_t>(safeBatch);
        ctx = llama_init_from_model(model, ctx_params);
    }

    if (!ctx) {
        LOGE("nativeLoadModel: falha em llama_init_from_model (n_ctx=%d, n_batch=%d) apos %lld ms",
             safeCtx, safeBatch, elapsed_ms(t_ctx));
        llama_model_free(model);
        return JNI_FALSE;
    }
    LOGI("nativeLoadModel: contexto criado em %lld ms (n_ctx=%d, n_threads=%d, n_batch=%d)",
         elapsed_ms(t_ctx), safeCtx, safeThreads, safeBatch);

    handle->model = model;
    handle->ctx = ctx;
    handle->vocab = llama_model_get_vocab(model);
    handle->n_ctx = safeCtx;
    handle->n_threads = safeThreads;
    handle->n_batch = safeBatch;

    LOGI("nativeLoadModel: concluido em %lld ms", elapsed_ms(t_start));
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
        LOGE("nativeGenerate: handle ou promptJ nulo");
        return env->NewStringUTF("");
    }
    const char* promptChars = env->GetStringUTFChars(promptJ, nullptr);
    if (!promptChars) {
        LOGE("nativeGenerate: GetStringUTFChars retornou nulo");
        return env->NewStringUTF("");
    }
    std::string prompt(promptChars);
    env->ReleaseStringUTFChars(promptJ, promptChars);

    std::string out = run_generation_core(
        handle,
        prompt,
        static_cast<int>(maxTokens),
        static_cast<float>(temperature),
        nullptr
    );
    return std_string_to_jstring(env, out);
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
    auto* handle = reinterpret_cast<EngineHandle*>(handlePtr);
    if (!handle || !promptJ) {
        LOGE("nativeGenerateConstrained: handle ou promptJ nulo");
        return env->NewStringUTF("");
    }
    const char* promptChars = env->GetStringUTFChars(promptJ, nullptr);
    if (!promptChars) {
        LOGE("nativeGenerateConstrained: GetStringUTFChars(prompt) retornou nulo");
        return env->NewStringUTF("");
    }
    std::string prompt(promptChars);
    env->ReleaseStringUTFChars(promptJ, promptChars);

    std::string grammar;
    if (grammarJ) {
        const char* grammarChars = env->GetStringUTFChars(grammarJ, nullptr);
        if (grammarChars) {
            grammar.assign(grammarChars);
            env->ReleaseStringUTFChars(grammarJ, grammarChars);
        }
    }

    std::string out = run_generation_core(
        handle,
        prompt,
        static_cast<int>(maxTokens),
        static_cast<float>(temperature),
        grammar.empty() ? nullptr : grammar.c_str()
    );
    return std_string_to_jstring(env, out);
}

JNIEXPORT void JNICALL
Java_com_gtstore_LocalAIEngine_nativeCancelGeneration(JNIEnv* env, jobject thiz, jlong handlePtr) {
    (void)env;
    (void)thiz;
    auto* handle = reinterpret_cast<EngineHandle*>(handlePtr);
    if (handle) {
        LOGW("nativeCancelGeneration solicitado para handle=%p", static_cast<void*>(handle));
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
    LOGI("nativeUnloadModel: modelo descarregado");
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
    LOGI("nativeDestroyHandle: handle destruido");
}

JNIEXPORT jstring JNICALL
Java_com_gtstore_LocalAIEngine_nativeDrainLogs(JNIEnv* env, jobject thiz) {
    (void)thiz;
    std::string drained = drain_log_buffer();
    return std_string_to_jstring(env, drained);
}

} // extern "C"
