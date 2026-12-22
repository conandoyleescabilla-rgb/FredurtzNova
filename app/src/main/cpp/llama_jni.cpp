#include <jni.h>
#include <android/log.h>
#include <atomic>
#include <string>
#include <vector>
#include <mutex>
#include <cstring>
#include <algorithm>
#include "llama.h"

#define TAG "FredurtzNovaJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static std::mutex g_mtx;
static std::atomic<bool> g_stop(false);
static llama_model * g_model = nullptr;
static llama_context * g_ctx = nullptr;
static int32_t g_n_ctx = 2048;

static void free_locked() {
    if (g_ctx) { llama_free(g_ctx); g_ctx = nullptr; }
    if (g_model) { llama_model_free(g_model); g_model = nullptr; }
}

static std::string format_chat(const std::vector<std::string> & roles,
                               const std::vector<std::string> & contents) {
    std::vector<llama_chat_message> msgs;
    msgs.reserve(roles.size());
    for (size_t i = 0; i < roles.size(); ++i) {
        msgs.push_back({roles[i].c_str(), contents[i].c_str()});
    }

    const char * tmpl = llama_model_chat_template(g_model, nullptr);
    if (tmpl && std::strlen(tmpl) > 0) {
        int32_t cap = 4096;
        std::vector<char> buf(cap);
        int32_t n = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), true, buf.data(), cap);
        if (n > cap) {
            buf.resize(n + 16);
            n = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(), true, buf.data(), (int32_t)buf.size());
        }
        if (n > 0) {
            return std::string(buf.data(), (size_t)n);
        }
    }

    std::string fallback;
    for (size_t i = 0; i < roles.size(); ++i) {
        fallback += "<|im_start|>" + roles[i] + "\n" + contents[i] + "<|im_end|>\n";
    }
    fallback += "<|im_start|>assistant\n";
    return fallback;
}

static void emit_bytes(JNIEnv * env, jobject cb, jmethodID mid, const char * data, int len) {
    if (!cb || !mid || len <= 0) return;
    jbyteArray arr = env->NewByteArray(len);
    if (!arr) return;
    env->SetByteArrayRegion(arr, 0, len, reinterpret_cast<const jbyte *>(data));
    env->CallVoidMethod(cb, mid, arr);
    env->DeleteLocalRef(arr);
}

extern "C" {

JNIEXPORT void JNICALL
Java_com_fredurtz_nova_LlamaNative_nativeInit(JNIEnv *, jclass) {
    llama_backend_init();
}

JNIEXPORT jboolean JNICALL
Java_com_fredurtz_nova_LlamaNative_nativeLoad(JNIEnv * env, jclass,
                                              jstring jpath, jint nCtx, jint nThreads) {
    std::lock_guard<std::mutex> lock(g_mtx);
    g_stop.store(false);
    free_locked();

    const char * path = env->GetStringUTFChars(jpath, nullptr);
    if (!path) return JNI_FALSE;

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    mparams.load_mode = LLAMA_LOAD_MODE_MMAP;

    g_model = llama_model_load_from_file(path, mparams);
    if (!g_model) {
        LOGI("mmap load failed, retrying without mmap");
        mparams.load_mode = LLAMA_LOAD_MODE_NONE;
        g_model = llama_model_load_from_file(path, mparams);
    }
    env->ReleaseStringUTFChars(jpath, path);

    if (!g_model) {
        LOGE("Failed to load model");
        return JNI_FALSE;
    }

    g_n_ctx = nCtx > 256 ? nCtx : 2048;
    int32_t th = nThreads > 0 ? nThreads : 4;

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = (uint32_t)g_n_ctx;
    cparams.n_batch = 512;
    cparams.n_threads = th;
    cparams.n_threads_batch = th;

    g_ctx = llama_init_from_model(g_model, cparams);
    if (!g_ctx) {
        LOGE("Failed to create context");
        free_locked();
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_fredurtz_nova_LlamaNative_nativeStop(JNIEnv *, jclass) {
    g_stop.store(true);
}

JNIEXPORT void JNICALL
Java_com_fredurtz_nova_LlamaNative_nativeFree(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lock(g_mtx);
    g_stop.store(true);
    free_locked();
}

JNIEXPORT jint JNICALL
Java_com_fredurtz_nova_LlamaNative_nativeGenerate(JNIEnv * env, jclass,
                                                  jobjectArray jroles,
                                                  jobjectArray jcontents,
                                                  jint maxTokens,
                                                  jfloat temp,
                                                  jfloat topP,
                                                  jint topK,
                                                  jfloat minP,
                                                  jfloat repPenalty,
                                                  jobject callback) {
    std::lock_guard<std::mutex> lock(g_mtx);
    if (!g_model || !g_ctx) return -1;
    g_stop.store(false);

    jsize nMsgs = env->GetArrayLength(jroles);
    std::vector<std::string> roles, contents;
    roles.reserve(nMsgs);
    contents.reserve(nMsgs);
    for (jsize i = 0; i < nMsgs; ++i) {
        auto jr = (jstring)env->GetObjectArrayElement(jroles, i);
        auto jc = (jstring)env->GetObjectArrayElement(jcontents, i);
        const char * rs = jr ? env->GetStringUTFChars(jr, nullptr) : "";
        const char * cs = jc ? env->GetStringUTFChars(jc, nullptr) : "";
        roles.emplace_back(rs);
        contents.emplace_back(cs);
        if (jr) { env->ReleaseStringUTFChars(jr, rs); env->DeleteLocalRef(jr); }
        if (jc) { env->ReleaseStringUTFChars(jc, cs); env->DeleteLocalRef(jc); }
    }

    std::string prompt = format_chat(roles, contents);
    const llama_vocab * vocab = llama_model_get_vocab(g_model);

    int32_t max_prompt_tok = g_n_ctx - 64;
    int32_t n_prompt = -llama_tokenize(vocab, prompt.c_str(), (int32_t)prompt.size(), nullptr, 0, true, true);
    if (n_prompt <= 0) return -2;

    std::vector<llama_token> tokens(n_prompt);
    int32_t tok_res = llama_tokenize(vocab, prompt.c_str(), (int32_t)prompt.size(),
                                     tokens.data(), (int32_t)tokens.size(), true, true);
    if (tok_res < 0) return -2;
    tokens.resize(tok_res);

    if ((int32_t)tokens.size() > max_prompt_tok) {
        tokens.erase(tokens.begin(), tokens.begin() + (tokens.size() - max_prompt_tok));
    }

    llama_memory_clear(llama_get_memory(g_ctx), true);

    const int32_t batch_cap = 256;
    for (int32_t i = 0; i < (int32_t)tokens.size(); i += batch_cap) {
        if (g_stop.load()) return 0;
        int32_t n_eval = std::min(batch_cap, (int32_t)tokens.size() - i);
        llama_batch batch = llama_batch_get_one(tokens.data() + i, n_eval);
        if (llama_decode(g_ctx, batch) != 0) return -3;
    }

    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    llama_sampler * smpl = llama_sampler_chain_init(sparams);
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(topK > 0 ? topK : 40));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_p(topP, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_min_p(minP, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_penalties(
            llama_vocab_n_tokens(vocab), 64, repPenalty, 0.0f, 0.0f));
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(temp));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    jclass cbCls = env->GetObjectClass(callback);
    jmethodID onTokenMid = env->GetMethodID(cbCls, "onTokenBytes", "([B)V");

    int32_t n_cur = (int32_t)tokens.size();
    int32_t limit = maxTokens > 0 ? maxTokens : (g_n_ctx - n_cur - 1);
    int32_t generated = 0;
    char piece[256];

    while (!g_stop.load() && generated < limit && n_cur < g_n_ctx - 2) {
        llama_token new_id = llama_sampler_sample(smpl, g_ctx, -1);
        if (llama_vocab_is_eog(vocab, new_id)) break;

        int32_t n_len = llama_token_to_piece(vocab, new_id, piece, sizeof(piece), 0, true);
        if (n_len > 0) {
            std::string s(piece, (size_t)n_len);
            if (s.find("<|im_end|>") != std::string::npos ||
                s.find("<|endoftext|>") != std::string::npos) {
                break;
            }
            emit_bytes(env, callback, onTokenMid, piece, n_len);
        }

        llama_batch next = llama_batch_get_one(&new_id, 1);
        if (llama_decode(g_ctx, next) != 0) break;
        n_cur++;
        generated++;
    }

    llama_sampler_free(smpl);
    env->DeleteLocalRef(cbCls);
    return generated;
}

}

