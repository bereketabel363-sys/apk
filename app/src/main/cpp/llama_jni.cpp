// Minimal JNI bridge to llama.cpp for app.commandcenter.ai.LlamaBridge
// Written against the current llama.cpp C API (llama_model_load_from_file / llama_init_from_model /
// llama_sampler_*). If you pin an older/newer llama.cpp revision, adjust the few renamed calls.
#include <jni.h>
#include <android/log.h>
#include <atomic>
#include <string>
#include <vector>
#include "llama.h"

#define TAG "ccllama"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

struct Handle {
    llama_model *model = nullptr;
    llama_context *ctx = nullptr;
    const llama_vocab *vocab = nullptr;
    int n_ctx = 0;
};

static std::atomic<bool> g_stop{false};
static bool g_backend = false;

// Length of the longest prefix of s that does not end in the middle of a UTF-8 sequence.
static size_t utf8_complete_prefix(const std::string &s) {
    size_t n = s.size();
    if (n == 0) return 0;
    size_t i = n;
    int back = 0;
    while (i > 0 && back < 4) {
        unsigned char c = (unsigned char) s[i - 1];
        if ((c & 0xC0) == 0x80) { i--; back++; continue; }   // continuation byte
        int need = (c >= 0xF0) ? 4 : (c >= 0xE0) ? 3 : (c >= 0xC0) ? 2 : 1;
        return (n - (i - 1) >= (size_t) need) ? n : (i - 1);
    }
    return n;
}

extern "C" JNIEXPORT jlong JNICALL
Java_app_commandcenter_ai_LlamaBridge_nativeLoad(JNIEnv *env, jobject, jstring jpath, jint n_ctx, jint threads) {
    if (!g_backend) { llama_backend_init(); g_backend = true; }
    const char *path = env->GetStringUTFChars(jpath, nullptr);
    llama_model_params mp = llama_model_default_params();
    mp.use_mmap = true;
    llama_model *model = llama_model_load_from_file(path, mp);
    env->ReleaseStringUTFChars(jpath, path);
    if (!model) { LOGE("model load failed"); return 0; }

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = n_ctx;
    cp.n_batch = 256;
    cp.n_ubatch = 256;
    cp.n_threads = threads;
    cp.n_threads_batch = threads;
    llama_context *ctx = llama_init_from_model(model, cp);
    if (!ctx) { llama_model_free(model); LOGE("context init failed"); return 0; }

    Handle *h = new Handle();
    h->model = model; h->ctx = ctx; h->vocab = llama_model_get_vocab(model); h->n_ctx = n_ctx;
    return (jlong) h;
}

extern "C" JNIEXPORT void JNICALL
Java_app_commandcenter_ai_LlamaBridge_nativeFree(JNIEnv *, jobject, jlong handle) {
    Handle *h = (Handle *) handle;
    if (!h) return;
    llama_free(h->ctx);
    llama_model_free(h->model);
    delete h;
}

extern "C" JNIEXPORT void JNICALL
Java_app_commandcenter_ai_LlamaBridge_nativeStop(JNIEnv *, jobject) { g_stop = true; }

// Returns number of generated tokens, or a negative error code.
extern "C" JNIEXPORT jint JNICALL
Java_app_commandcenter_ai_LlamaBridge_nativeGenerate(JNIEnv *env, jobject, jlong handle, jstring jprompt,
                                                     jint max_tokens, jobject callback) {
    Handle *h = (Handle *) handle;
    if (!h) return -1;
    g_stop = false;

    jclass cbClass = env->GetObjectClass(callback);
    jmethodID onToken = env->GetMethodID(cbClass, "onToken", "(Ljava/lang/String;)Z");
    if (!onToken) return -2;

    const char *p = env->GetStringUTFChars(jprompt, nullptr);
    std::string prompt(p);
    env->ReleaseStringUTFChars(jprompt, p);

    // tokenize (ChatML control tokens are in the text, so parse_special = true; no BOS needed for Qwen/SmolLM2)
    int n = -llama_tokenize(h->vocab, prompt.c_str(), (int) prompt.size(), nullptr, 0, false, true);
    if (n <= 0) return -3;
    std::vector<llama_token> toks(n);
    if (llama_tokenize(h->vocab, prompt.c_str(), (int) prompt.size(), toks.data(), n, false, true) < 0) return -3;
    if (n + 8 >= h->n_ctx) return -4;   // prompt does not fit; Kotlin side should have trimmed it

    llama_memory_clear(llama_get_memory(h->ctx), true);

    // feed the prompt in batches
    const int B = 256;
    for (int i = 0; i < n; i += B) {
        if (g_stop) return 0;
        int cnt = (n - i < B) ? (n - i) : B;
        llama_batch b = llama_batch_get_one(toks.data() + i, cnt);
        if (llama_decode(h->ctx, b) != 0) return -5;
    }

    llama_sampler *smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.9f, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(0.7f));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    std::string pending;
    int generated = 0;
    int limit = max_tokens;
    if (n + limit >= h->n_ctx) limit = h->n_ctx - n - 1;

    while (generated < limit && !g_stop) {
        llama_token tok = llama_sampler_sample(smpl, h->ctx, -1);
        if (llama_vocab_is_eog(h->vocab, tok)) break;

        char buf[256];
        int len = llama_token_to_piece(h->vocab, tok, buf, sizeof(buf), 0, true);
        if (len > 0) pending.append(buf, len);

        size_t ok = utf8_complete_prefix(pending);
        if (ok > 0) {
            std::string out = pending.substr(0, ok);
            pending.erase(0, ok);
            jstring js = env->NewStringUTF(out.c_str());
            jboolean cont = env->CallBooleanMethod(callback, onToken, js);
            env->DeleteLocalRef(js);
            if (!cont) break;
        }

        llama_batch nb = llama_batch_get_one(&tok, 1);
        if (llama_decode(h->ctx, nb) != 0) break;
        generated++;
    }
    llama_sampler_free(smpl);
    return generated;
}
