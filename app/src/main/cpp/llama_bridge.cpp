#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <mutex>
#include <string>
#include <sys/stat.h>
#include <vector>

#if defined(MIMI_HAS_LLAMA_CPP) && MIMI_HAS_LLAMA_CPP == 1
#include "llama.h"
#endif

#define LOG_TAG "MimiLlama"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

std::mutex g_mutex;
std::atomic<bool> g_cancel_requested{false};
std::atomic<int64_t> g_deadline_ms{0};
std::string g_loaded_path;
std::string g_model_info;
std::string g_last_error;

int64_t now_ms() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

void set_error_locked(const std::string& msg) {
    g_last_error = msg;
    LOGE("%s", msg.c_str());
}

#if defined(MIMI_HAS_LLAMA_CPP) && MIMI_HAS_LLAMA_CPP == 1
llama_model* g_model = nullptr;
llama_context* g_ctx = nullptr;
bool g_backend_initialized = false;

bool abort_callback(void* /*data*/) {
    if (g_cancel_requested.load(std::memory_order_relaxed)) return true;
    const int64_t deadline = g_deadline_ms.load(std::memory_order_relaxed);
    return deadline > 0 && now_ms() > deadline;
}

void unload_locked() {
    if (g_ctx != nullptr) {
        llama_free(g_ctx);
        g_ctx = nullptr;
    }
    if (g_model != nullptr) {
        llama_model_free(g_model);
        g_model = nullptr;
    }
    g_loaded_path.clear();
    g_model_info.clear();
}

std::string safe_jstring_to_utf8(JNIEnv* env, jstring jstr) {
    if (jstr == nullptr) return {};
    const char* chars = env->GetStringUTFChars(jstr, nullptr);
    if (chars == nullptr) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(jstr, chars);
    return out;
}

bool contains_stop_sequence(const std::string& text, const std::vector<std::string>& stops, size_t& cut_pos) {
    for (const auto& stop : stops) {
        if (stop.empty()) continue;
        size_t pos = text.find(stop);
        if (pos != std::string::npos) {
            cut_pos = pos;
            return true;
        }
    }
    return false;
}

std::string trim_utf8_safe_tail(const std::string& s) {
    size_t start = 0;
    while (start < s.size() && (s[start] == ' ' || s[start] == '\n' || s[start] == '\r' || s[start] == '\t')) {
        ++start;
    }
    size_t end = s.size();
    while (end > start && (s[end - 1] == ' ' || s[end - 1] == '\n' || s[end - 1] == '\r' || s[end - 1] == '\t')) {
        --end;
    }
    return s.substr(start, end - start);
}

// Ensure we never pass invalid modified-UTF8 bytes to JNI NewStringUTF
std::string sanitize_utf8_prefix(const std::string& input, std::string& pending) {
    std::string combined = pending + input;
    pending.clear();
    if (combined.empty()) return {};

    size_t len = combined.size();
    size_t valid_end = len;
    if (len >= 1) {
        unsigned char last = static_cast<unsigned char>(combined[len - 1]);
        if ((last & 0x80) != 0) {
            size_t back = 1;
            while (back <= 3 && back < len &&
                   (static_cast<unsigned char>(combined[len - back]) & 0xC0) == 0x80) {
                ++back;
            }
            unsigned char lead = static_cast<unsigned char>(combined[len - back]);
            size_t expected = 1;
            if ((lead & 0xE0) == 0xC0) expected = 2;
            else if ((lead & 0xF0) == 0xE0) expected = 3;
            else if ((lead & 0xF8) == 0xF0) expected = 4;
            if (back < expected) {
                valid_end = len - back;
                pending = combined.substr(valid_end);
            }
        }
    }
    return combined.substr(0, valid_end);
}
#endif

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_mimi_assistant_llm_LlamaBridge_nativeHasRealBackend(JNIEnv* /*env*/, jobject /*thiz*/) {
#if defined(MIMI_HAS_LLAMA_CPP) && MIMI_HAS_LLAMA_CPP == 1
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

JNIEXPORT jstring JNICALL
Java_com_mimi_assistant_llm_LlamaBridge_nativeGetLastError(JNIEnv* env, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_mutex);
    return env->NewStringUTF(g_last_error.c_str());
}

JNIEXPORT jboolean JNICALL
Java_com_mimi_assistant_llm_LlamaBridge_nativeIsLoaded(JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_mutex);
#if defined(MIMI_HAS_LLAMA_CPP) && MIMI_HAS_LLAMA_CPP == 1
    const bool loaded = (g_model != nullptr && g_ctx != nullptr);
    return loaded ? JNI_TRUE : JNI_FALSE;
#else
    // Never report a stub build as connected.
    return JNI_FALSE;
#endif
}

JNIEXPORT jstring JNICALL
Java_com_mimi_assistant_llm_LlamaBridge_nativeGetModelInfo(JNIEnv* env, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_mutex);
    return env->NewStringUTF(g_model_info.c_str());
}

JNIEXPORT jboolean JNICALL
Java_com_mimi_assistant_llm_LlamaBridge_nativeLoadModel(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring jpath,
    jint n_ctx,
    jint n_threads
) {
    std::lock_guard<std::mutex> lock(g_mutex);
    g_cancel_requested.store(false);
    g_last_error.clear();

    if (jpath == nullptr) {
        set_error_locked("Model path is null");
        return JNI_FALSE;
    }
    const char* path_chars = env->GetStringUTFChars(jpath, nullptr);
    if (path_chars == nullptr) {
        set_error_locked("Cannot read model path string");
        return JNI_FALSE;
    }
    std::string model_path(path_chars);
    env->ReleaseStringUTFChars(jpath, path_chars);

    // Validate the model file before touching the native loader.
    struct stat st{};
    if (model_path.empty() || stat(model_path.c_str(), &st) != 0) {
        set_error_locked("Model file not found: " + model_path);
        return JNI_FALSE;
    }
    if (!S_ISREG(st.st_mode)) {
        set_error_locked("Model path is not a regular file: " + model_path);
        return JNI_FALSE;
    }
    if (st.st_size <= 0) {
        set_error_locked("Model file is empty (0 bytes): " + model_path);
        return JNI_FALSE;
    }
    {
        std::ifstream probe(model_path, std::ios::binary);
        if (!probe.good()) {
            set_error_locked("Model file is not readable: " + model_path);
            return JNI_FALSE;
        }
        probe.close();
    }
    LOGI("Model file verified: %s (%lld bytes)", model_path.c_str(), static_cast<long long>(st.st_size));

#if defined(MIMI_HAS_LLAMA_CPP) && MIMI_HAS_LLAMA_CPP == 1
    unload_locked();

    if (!g_backend_initialized) {
        llama_backend_init();
        g_backend_initialized = true;
    }

    const uint32_t ctx_size = static_cast<uint32_t>(n_ctx > 256 ? n_ctx : 2048);
    const int32_t threads = n_threads > 0 ? n_threads : 4;
    LOGI("Loading GGUF model (ctx=%u, threads=%d)", ctx_size, threads);

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0; // CPU-only offline Android execution
    mparams.load_mode = LLAMA_LOAD_MODE_MMAP;

    g_model = llama_model_load_from_file(model_path.c_str(), mparams);
    if (g_model == nullptr) {
        unload_locked();
        set_error_locked("llama_model_load_from_file failed (corrupt/incompatible GGUF or out of memory): " + model_path);
        g_model_info = g_last_error;
        return JNI_FALSE;
    }

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = ctx_size;
    cparams.n_batch = 256;
    cparams.n_threads = threads;
    cparams.n_threads_batch = threads;
    cparams.no_perf = true;

    g_ctx = llama_init_from_model(g_model, cparams);
    if (g_ctx == nullptr) {
        unload_locked();
        set_error_locked("llama_init_from_model failed (not enough memory for context)");
        g_model_info = g_last_error;
        return JNI_FALSE;
    }

    const llama_vocab* vocab = llama_model_get_vocab(g_model);
    if (vocab == nullptr) {
        unload_locked();
        set_error_locked("llama_model_get_vocab returned null");
        g_model_info = g_last_error;
        return JNI_FALSE;
    }

    llama_set_abort_callback(g_ctx, abort_callback, nullptr);

    char desc[256] = {0};
    llama_model_desc(g_model, desc, sizeof(desc));
    const double size_gb = static_cast<double>(llama_model_size(g_model)) / (1024.0 * 1024.0 * 1024.0);
    char info_buf[384] = {0};
    std::snprintf(info_buf, sizeof(info_buf), "%s (%.2f GB, ctx=%u)", desc, size_gb, llama_n_ctx(g_ctx));

    // Final sanity check: never report success without live pointers.
    if (g_model == nullptr || g_ctx == nullptr) {
        unload_locked();
        set_error_locked("Model load finished without valid native pointers");
        return JNI_FALSE;
    }

    g_loaded_path = model_path;
    g_model_info = info_buf;
    LOGI("Model loaded: %s", g_model_info.c_str());
    return JNI_TRUE;
#else
    g_loaded_path.clear();
    g_model_info = "Stub backend (llama.cpp not compiled in)";
    set_error_locked("Native llama.cpp backend is not compiled into libmimi_llama.so");
    return JNI_FALSE;
#endif
}

JNIEXPORT void JNICALL
Java_com_mimi_assistant_llm_LlamaBridge_nativeUnloadModel(JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_mutex);
    g_cancel_requested.store(true);
    g_deadline_ms.store(0);
#if defined(MIMI_HAS_LLAMA_CPP) && MIMI_HAS_LLAMA_CPP == 1
    unload_locked();
#else
    g_loaded_path.clear();
    g_model_info.clear();
#endif
}

JNIEXPORT void JNICALL
Java_com_mimi_assistant_llm_LlamaBridge_nativeCancel(JNIEnv* /*env*/, jobject /*thiz*/) {
    g_cancel_requested.store(true, std::memory_order_relaxed);
}

JNIEXPORT jstring JNICALL
Java_com_mimi_assistant_llm_LlamaBridge_nativeGenerate(
    JNIEnv* env,
    jobject thiz,
    jstring jprompt,
    jint max_tokens,
    jfloat temperature,
    jfloat top_p,
    jobject callback
) {
    std::lock_guard<std::mutex> lock(g_mutex);
    g_cancel_requested.store(false);
    g_deadline_ms.store(0);

#if defined(MIMI_HAS_LLAMA_CPP) && MIMI_HAS_LLAMA_CPP == 1
    if (g_model == nullptr || g_ctx == nullptr) {
        set_error_locked("Generation requested before a model was loaded");
        return env->NewStringUTF("");
    }

    const std::string prompt = safe_jstring_to_utf8(env, jprompt);
    if (prompt.empty()) {
        set_error_locked("Empty prompt");
        return env->NewStringUTF("");
    }

    // Clear KV cache for clean turn generation with full formatted prompt
    llama_memory_clear(llama_get_memory(g_ctx), true);

    const llama_vocab* vocab = llama_model_get_vocab(g_model);
    if (vocab == nullptr) {
        set_error_locked("Vocabulary is null");
        return env->NewStringUTF("");
    }
    const int32_t n_ctx = static_cast<int32_t>(llama_n_ctx(g_ctx));
    const int32_t max_prompt_tokens = std::max(64, n_ctx - 128);

    std::vector<llama_token> tokens(static_cast<size_t>(max_prompt_tokens));
    int32_t n_prompt = llama_tokenize(
        vocab,
        prompt.c_str(),
        static_cast<int32_t>(prompt.size()),
        tokens.data(),
        static_cast<int32_t>(tokens.size()),
        true,
        true
    );

    if (n_prompt < 0) {
        tokens.resize(static_cast<size_t>(-n_prompt));
        n_prompt = llama_tokenize(
            vocab,
            prompt.c_str(),
            static_cast<int32_t>(prompt.size()),
            tokens.data(),
            static_cast<int32_t>(tokens.size()),
            true,
            true
        );
    }

    if (n_prompt <= 0) {
        set_error_locked("Tokenization failed (n_prompt=" + std::to_string(n_prompt) + ")");
        return env->NewStringUTF("");
    }

    if (n_prompt > max_prompt_tokens) {
        // Keep the newest tail tokens if prompt exceeds context
        tokens.erase(tokens.begin(), tokens.begin() + (n_prompt - max_prompt_tokens));
        n_prompt = max_prompt_tokens;
    } else {
        tokens.resize(static_cast<size_t>(n_prompt));
    }

    // Hard wall-clock guard so a slow model can never hang the assistant forever.
    constexpr int64_t kGenerationTimeoutMs = 55'000;
    g_deadline_ms.store(now_ms() + kGenerationTimeoutMs, std::memory_order_relaxed);

    jmethodID on_token_method = nullptr;
    if (callback != nullptr) {
        jclass cb_cls = env->GetObjectClass(callback);
        if (cb_cls != nullptr) {
            on_token_method = env->GetMethodID(cb_cls, "onToken", "(Ljava/lang/String;)V");
            env->DeleteLocalRef(cb_cls);
        }
    }

    const int32_t batch_size = 256;
    for (int32_t offset = 0; offset < n_prompt; offset += batch_size) {
        if (g_cancel_requested.load(std::memory_order_relaxed) ||
            now_ms() > g_deadline_ms.load(std::memory_order_relaxed)) {
            g_deadline_ms.store(0);
            set_error_locked("Generation aborted during prompt prefill (timeout/cancel)");
            return env->NewStringUTF("");
        }
        const int32_t chunk = std::min(batch_size, n_prompt - offset);
        llama_batch batch = llama_batch_get_one(tokens.data() + offset, chunk);
        if (llama_decode(g_ctx, batch) != 0) {
            g_deadline_ms.store(0);
            set_error_locked("llama_decode failed during prompt prefill");
            return env->NewStringUTF("");
        }
    }

    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    sparams.no_perf = true;
    llama_sampler* smpl = llama_sampler_chain_init(sparams);
    const int32_t n_vocab = llama_vocab_n_tokens(vocab);
    llama_sampler_chain_add(smpl, llama_sampler_init_penalties(n_vocab, 64, 1.12f, 0.0f, 0.0f));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_p(top_p > 0.0f ? top_p : 0.9f, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature >= 0.0f ? temperature : 0.65f));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    const std::vector<std::string> stop_sequences = {
        "<end_of_turn>",
        "<start_of_turn>",
        "</s>",
        "<|eot_id|>"
    };

    int32_t token_limit = max_tokens > 0 ? max_tokens : 220;
    token_limit = std::min(token_limit, 320);
    token_limit = std::min(token_limit, n_ctx - n_prompt - 4);
    if (token_limit < 1) token_limit = 1;

    std::string generated;
    std::string pending_utf8;
    char piece_buf[256];

    for (int32_t step = 0; step < token_limit; ++step) {
        if (g_cancel_requested.load(std::memory_order_relaxed) ||
            now_ms() > g_deadline_ms.load(std::memory_order_relaxed)) {
            if (step == 0) {
                set_error_locked("Generation timed out or was cancelled");
            }
            break;
        }

        const llama_token next_tok = llama_sampler_sample(smpl, g_ctx, -1);
        llama_sampler_accept(smpl, next_tok);

        if (llama_vocab_is_eog(vocab, next_tok)) {
            break;
        }

        const int32_t n_bytes = llama_token_to_piece(vocab, next_tok, piece_buf, sizeof(piece_buf), 0, true);
        if (n_bytes > 0) {
            std::string raw_piece(piece_buf, static_cast<size_t>(n_bytes));
            generated += raw_piece;

            size_t cut_pos = 0;
            if (contains_stop_sequence(generated, stop_sequences, cut_pos)) {
                generated = generated.substr(0, cut_pos);
                break;
            }

            if (callback != nullptr && on_token_method != nullptr) {
                std::string safe_chunk = sanitize_utf8_prefix(raw_piece, pending_utf8);
                if (!safe_chunk.empty()) {
                    jstring jchunk = env->NewStringUTF(safe_chunk.c_str());
                    if (jchunk != nullptr) {
                        env->CallVoidMethod(callback, on_token_method, jchunk);
                        env->DeleteLocalRef(jchunk);
                        if (env->ExceptionCheck()) {
                            env->ExceptionClear();
                            break;
                        }
                    }
                }
            }
        }

        llama_token tok_arr[1] = {next_tok};
        llama_batch next_batch = llama_batch_get_one(tok_arr, 1);
        if (llama_decode(g_ctx, next_batch) != 0) {
            LOGE("llama_decode failed during generation step %d", step);
            break;
        }
    }
    g_deadline_ms.store(0);
    llama_sampler_free(smpl);

    const std::string cleaned = trim_utf8_safe_tail(generated);
    return env->NewStringUTF(cleaned.c_str());
#else
    (void)thiz;
    (void)jprompt;
    (void)max_tokens;
    (void)temperature;
    (void)top_p;
    (void)callback;
    return env->NewStringUTF("");
#endif
}

} // extern "C"
