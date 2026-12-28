// llama_jni.cpp -- JNI bridge for llama.cpp (include/llama.h API)
// Phase 2: LlamaEngineImpl native backend
// llama.cpp API: gguf, llama_model_load_from_file, llama_sampler_chain_init
// Build: cmake/ndk-build → libllama_jni.so

#include <jni.h>
#include <llama.h>
#include <gguf.h>
#include <algorithm>
#include <atomic>
#include <thread>
#include <mutex>
#include <unordered_map>
#include <cstring>
#include <cstdint>
#include <vector>
#include <string>
#include <android/log.h>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "LlamaJni", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "LlamaJni", __VA_ARGS__)

// Multimodal (mtmd) support from llama.cpp tools/mtmd
#include "mtmd.h"
#include "mtmd-helper.h"

namespace {

struct LlamaJniContext {
    llama_model*   model    = nullptr;
    llama_context* ctx     = nullptr;
    llama_sampler* smpl     = nullptr;
    mtmd_context*  mtmd     = nullptr;
    llama_token    id_eos   = -1;
    llama_token    id_pad   = -1;
    int            n_ctx    = 0;
    llama_pos      n_past   = 0;
    std::string    chat_tpl;
    std::atomic<bool> abort{false};
    std::thread*   worker   = nullptr;
    std::mutex     mu;
    bool           running  = false;
};

std::unordered_map<jlong, LlamaJniContext*>& ctxMap() {
    static std::unordered_map<jlong, LlamaJniContext*> m;
    return m;
}
std::mutex& mapMu() { static std::mutex m; return m; }

// Read chat_template from GGUF metadata using gguf_init_from_file(params)
std::string readChatTemplate(const char* path) {
    struct gguf_init_params params = {};
    params.no_alloc = true;
    params.ctx = nullptr;
    struct gguf_context* g = gguf_init_from_file(path, params);
    if (!g) { LOGE("gguf_init_from_file failed: %s", path); return ""; }
    int ki = gguf_find_key(g, "tokenizer.chat_template");
    std::string t;
    if (ki >= 0) {
        const char* v = gguf_get_val_str(g, ki);
        if (v) t = v;
    }
    gguf_free(g);
    LOGI("chat_template: %s", t.empty() ? "(none)" : "found");
    return t;
}

// Tokenize using llama_tokenize(vocab, ...) — vocab from llama_model_get_vocab
std::vector<llama_token> tokenizeWithVocab(const llama_vocab* vocab, const std::string& text) {
    std::vector<llama_token> result;
    int n = llama_tokenize(vocab, text.c_str(), (int)text.size(), nullptr, 0, true, true);
    // With zero capacity, the pinned API returns minus the required size.
    if (n >= 0 || n == INT32_MIN) return result;
    result.resize(-n);
    int count = llama_tokenize(vocab, text.c_str(), (int)text.size(), result.data(), -n, true, true);
    if (count <= 0) return {};
    result.resize(count);
    return result;
}

// Token fragments are raw UTF-8 bytes, which need not be whole code points.
// NewStringUTF expects modified UTF-8 and cannot preserve arbitrary fragments.
bool emitToken(JNIEnv * env, jobject callback, jmethodID method, const llama_vocab* vocab, llama_token tok) {
    char small[256];
    char * data = small;
    std::vector<char> large;
    int n = llama_token_to_piece(vocab, tok, small, sizeof(small), 0, true);
    if (n < 0 && n != INT32_MIN) {
        large.resize(-n);
        data = large.data();
        n = llama_token_to_piece(vocab, tok, data, (int)large.size(), 0, true);
    }
    if (n <= 0) return n == 0;
    jbyteArray bytes = env->NewByteArray(n);
    if (bytes) {
        env->SetByteArrayRegion(bytes, 0, n, reinterpret_cast<const jbyte *>(data));
        if (!env->ExceptionCheck()) env->CallVoidMethod(callback, method, bytes);
        env->DeleteLocalRef(bytes);
    }
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return false;
    }
    return bytes != nullptr;
}

llama_sampler* buildSampler() {
    auto sparams = llama_sampler_chain_default_params();
    sparams.no_perf = true;
    llama_sampler* chain = llama_sampler_chain_init(sparams);
    if (!chain) return nullptr;
    llama_sampler_chain_add(chain, llama_sampler_init_penalties(40, 1.1f, 0.0f, 0.0f));
    llama_sampler_chain_add(chain, llama_sampler_init_top_k(40));
    llama_sampler_chain_add(chain, llama_sampler_init_top_p(0.95f, 1));
    llama_sampler_chain_add(chain, llama_sampler_init_temp(0.7f));
    llama_sampler_chain_add(chain, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
    return chain;
}

// llama_batch_get_one supplies sequence 0 and automatic positions. Its
// optional pos / seq_id fields are null, not writable storage.
bool decodePrompt(LlamaJniContext * ctx, std::vector<llama_token>& tokens) {
    const size_t limit = llama_n_batch(ctx->ctx);
    if (limit == 0) return false;
    for (size_t i = 0; i < tokens.size();) {
        if (ctx->abort.load()) return false;
        const int32_t count = (int32_t)std::min(limit, tokens.size() - i);
        if (llama_decode(ctx->ctx, llama_batch_get_one(tokens.data() + i, count)) != 0) return false;
        i += count;
        ctx->n_past += count;
    }
    return true;
}

// Both text and vision generation must report decode errors and cancellation
// as failures. A partial reply must never be committed as a completed turn.
bool generateReply(LlamaJniContext * ctx, JNIEnv * env, jobject callback, jmethodID midTok,
                   int maxTokens) {
    const llama_vocab* vocab = llama_model_get_vocab(ctx->model);
    for (int generated = 0; generated < maxTokens; ++generated) {
        if (ctx->abort.load()) return false;
        llama_token tok = llama_sampler_sample(ctx->smpl, ctx->ctx, -1);
        if (llama_vocab_is_eog(vocab, tok) || tok == ctx->id_pad) break;
        if (ctx->n_past >= ctx->n_ctx || llama_decode(ctx->ctx, llama_batch_get_one(&tok, 1)) != 0) {
            LOGE("decode failed at token %d", generated);
            return false;
        }
        ++ctx->n_past;
        if (!emitToken(env, callback, midTok, vocab, tok)) return false;
    }
    return !ctx->abort.load();
}

} // anonymous namespace

// ── JNI Methods ────────────────────────────────────────────────────────────────

extern "C" {

// JNIEXPORT + JNICALL already in registration array below
static jlong JNICALL nativeInitEngine(JNIEnv* env, jclass, jstring jModelPath, jstring jMmprojPath) {
    const char* modelPath = env->GetStringUTFChars(jModelPath, nullptr);
    const char* mmprojPath = jMmprojPath ? env->GetStringUTFChars(jMmprojPath, nullptr) : nullptr;
    if (!modelPath) return 0L;

    llama_backend_init(); // call once per process

    auto* ctx = new LlamaJniContext();

    // 1. Load model
    auto mparams = llama_model_default_params();
    mparams.n_gpu_layers = 99;       // max GPU offload (Vulkan/CPU)
    mparams.use_mmap     = true;
    mparams.use_mlock    = false;
    mparams.progress_callback = nullptr;
    ctx->model = llama_model_load_from_file(modelPath, mparams);
    if (!ctx->model) {
        LOGE("llama_model_load_from_file failed: %s", modelPath);
        env->ReleaseStringUTFChars(jModelPath, modelPath);
        if (mmprojPath) env->ReleaseStringUTFChars(jMmprojPath, mmprojPath);
        delete ctx;
        return 0L;
    }

    // 2. Read chat_template from GGUF metadata
    ctx->chat_tpl = readChatTemplate(modelPath);

    // 3. Create context
    auto cparams = llama_context_default_params();
    ctx->n_ctx = llama_model_n_ctx_train(ctx->model);
    if (ctx->n_ctx == 0) ctx->n_ctx = 4096;
    cparams.n_ctx   = ctx->n_ctx;
    cparams.n_batch = 512;
    cparams.no_perf = true;
    // use as many threads as available - 1
    int nth = (int)std::thread::hardware_concurrency();
    if (nth > 1) nth--;
    cparams.n_threads        = nth;
    cparams.n_threads_batch  = nth;
    ctx->ctx = llama_init_from_model(ctx->model, cparams);
    if (!ctx->ctx) {
        LOGE("llama_init_from_model failed");
        llama_model_free(ctx->model);
        env->ReleaseStringUTFChars(jModelPath, modelPath);
        if (mmprojPath) env->ReleaseStringUTFChars(jMmprojPath, mmprojPath);
        delete ctx;
        return 0L;
    }

    // 4. Build sampler chain
    ctx->smpl = buildSampler();
    if (!ctx->smpl) {
        LOGE("sampler chain init failed");
        llama_free(ctx->ctx);
        llama_model_free(ctx->model);
        env->ReleaseStringUTFChars(jModelPath, modelPath);
        if (mmprojPath) env->ReleaseStringUTFChars(jMmprojPath, mmprojPath);
        delete ctx;
        return 0L;
    }

    // 5. Init mtmd (multimodal projector), optional
    if (mmprojPath && std::strlen(mmprojPath) > 0) {
        mtmd_context_params mp = mtmd_context_params_default();
        mp.use_gpu = true;
        mp.print_timings = false;
        mp.n_threads = nth;
        mp.media_marker = mtmd_default_marker();

        ctx->mtmd = mtmd_init_from_file(mmprojPath, ctx->model, mp);
        if (ctx->mtmd) {
            LOGI("mtmd init OK (vision=%d audio=%d)", (int)mtmd_support_vision(ctx->mtmd), (int)mtmd_support_audio(ctx->mtmd));
        } else {
            LOGE("mtmd init failed, continuing as text-only (mmproj=%s)", mmprojPath);
        }
    }

    // 5. EOS / PAD tokens
    const llama_vocab* vocab = llama_model_get_vocab(ctx->model);
    ctx->id_eos = llama_vocab_eos(vocab);
    ctx->id_pad = llama_vocab_pad(vocab);
    LOGI("init done: n_ctx=%d nth=%d id_eos=%d id_pad=%d",
         ctx->n_ctx, nth, (int)ctx->id_eos, (int)ctx->id_pad);
    LOGI("llama.cpp backend ready");

    env->ReleaseStringUTFChars(jModelPath, modelPath);
    if (mmprojPath) env->ReleaseStringUTFChars(jMmprojPath, mmprojPath);
    jlong ptr = reinterpret_cast<jlong>(ctx);
    { std::lock_guard<std::mutex> lg(mapMu()); ctxMap()[ptr] = ctx; }
    return ptr;
}

// Calls that start, abort or release a worker are serialized by the Kotlin
// engine. Join the previous worker before reusing the context, even if its
// completion callback already reached the UI.
static void finishWorker(LlamaJniContext* ctx) {
    if (!ctx->worker) return;
    ctx->abort.store(true);
    if (ctx->worker->joinable()) ctx->worker->join();
    delete ctx->worker;
    ctx->worker = nullptr;
}

static void JNICALL nativeFree(JNIEnv*, jclass, jlong jptr) {
    auto* ctx = reinterpret_cast<LlamaJniContext*>(jptr);
    if (!ctx) return;
    finishWorker(ctx);
    if (ctx->smpl)  { llama_sampler_free(ctx->smpl);  ctx->smpl  = nullptr; }
    if (ctx->mtmd)  { mtmd_free(ctx->mtmd);           ctx->mtmd  = nullptr; }
    if (ctx->ctx)   { llama_free(ctx->ctx);           ctx->ctx   = nullptr; }
    if (ctx->model) { llama_model_free(ctx->model);  ctx->model = nullptr; }
    { std::lock_guard<std::mutex> lg(mapMu()); ctxMap().erase(jptr); }
    delete ctx;
    LOGI("engine freed");
}

static jstring JNICALL nativeGetChatTemplate(JNIEnv* env, jclass, jlong jptr) {
    auto* ctx = reinterpret_cast<LlamaJniContext*>(jptr);
    if (!ctx) return env->NewStringUTF("");
    return env->NewStringUTF(ctx->chat_tpl.c_str());
}

// Inference runs on a background thread; tokens stream back via JNI callback
static void JNICALL nativeGenerateStream(JNIEnv* env, jclass, jlong jptr,
                                        jbyteArray jPrompt, jint jMaxTokens, jobject jCallback) {
    auto* ctx = reinterpret_cast<LlamaJniContext*>(jptr);
    if (!ctx) return;

    finishWorker(ctx);
    std::string prompt(env->GetArrayLength(jPrompt), '\0');
    env->GetByteArrayRegion(jPrompt, 0, (jsize)prompt.size(), reinterpret_cast<jbyte *>(prompt.data()));
    if (env->ExceptionCheck()) return;

    jobject callback = env->NewGlobalRef(jCallback);

    // Get JavaVM* from the calling thread's JNIEnv.
    // This is safe because JNIEnv is thread-local but JavaVM* is global.
    JavaVM* jvm = nullptr;
    env->GetJavaVM(&jvm);

    {
        std::lock_guard<std::mutex> lg(ctx->mu);
        if (ctx->running) {
            env->DeleteGlobalRef(callback);
            return;
        }
        ctx->running = true;
        ctx->abort.store(false);
    }

    // Capture thread-safe data: JavaVM*, ctx ptr, owned prompt, maxTokens, callback ref.
    // Do NOT capture 'env' — it is thread-local to the calling thread and invalid here.
    ctx->worker = new std::thread([jvm, ctx, prompt = std::move(prompt), jMaxTokens, callback]() {
        JNIEnv* tenv = nullptr;
        bool attached = false;
        jint stat = jvm->GetEnv((void**)&tenv, JNI_VERSION_1_6);
        if (stat == JNI_EDETACHED) {
            if (jvm->AttachCurrentThreadAsDaemon(&tenv, nullptr) != JNI_OK) {
                // Failed to attach — cannot make JNI calls, terminate thread safely.
                LOGE("JNI AttachCurrentThread failed");
                { std::lock_guard<std::mutex> lg(ctx->mu); ctx->running = false; }
                return;
            }
            attached = true;
        } else if (stat != JNI_OK || !tenv) {
            LOGE("JNI GetEnv returned unexpected status: %d", stat);
            { std::lock_guard<std::mutex> lg(ctx->mu); ctx->running = false; }
            return;
        }

        jclass  cls      = tenv->GetObjectClass(callback);
        jmethodID midTok  = tenv->GetMethodID(cls, "onToken",  "([B)V");
        jmethodID midDone = tenv->GetMethodID(cls, "onDone",   "()V");
        jmethodID midErr  = tenv->GetMethodID(cls, "onError",  "(Ljava/lang/String;)V");

        const llama_vocab* vocab = llama_model_get_vocab(ctx->model);
        bool ok = false;

        do {
            // Reset state for single-turn generation
            ctx->n_past = 0;
            llama_memory_clear(llama_get_memory(ctx->ctx), true);
            llama_sampler_reset(ctx->smpl);

            // Tokenize prompt
            auto promptTokens = tokenizeWithVocab(vocab, prompt);
            if (promptTokens.empty()) {
                LOGE("prompt tokenize failed");
                break;
            }
            if ((int)promptTokens.size() + jMaxTokens > ctx->n_ctx) {
                LOGE("context overflow: prompt=%d max=%d n_ctx=%d",
                     (int)promptTokens.size(), jMaxTokens, ctx->n_ctx);
                break;
            }

            if (!decodePrompt(ctx, promptTokens)) {
                LOGE("prompt decode failed");
                break;
            }
            ok = generateReply(ctx, tenv, callback, midTok, jMaxTokens);
        } while (false);

        if (ok) {
            tenv->CallVoidMethod(callback, midDone);
        } else {
            jstring jerr = tenv->NewStringUTF("inference error");
            tenv->CallVoidMethod(callback, midErr, jerr);
            tenv->DeleteLocalRef(jerr);
        }
        tenv->DeleteGlobalRef(callback);

        if (attached) {
            jvm->DetachCurrentThread();
        }

        // Reset context state
        {
            std::lock_guard<std::mutex> lg(ctx->mu);
            ctx->running = false;
            ctx->n_past  = 0;
        }
    });

}

// Prompt + one image attachment (RGB bytes) encoded via mtmd.
static void JNICALL nativeGenerateStreamWithMedia(JNIEnv* env, jclass, jlong jptr,
                                                 jbyteArray jPrompt, jbyteArray jRgb,
                                                 jint jWidth, jint jHeight,
                                                 jint jMaxTokens, jobject jCallback) {
    auto* ctx = reinterpret_cast<LlamaJniContext*>(jptr);
    if (!ctx || !ctx->mtmd) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "Image model unavailable");
        return;
    }

    finishWorker(ctx);
    std::string prompt(env->GetArrayLength(jPrompt), '\0');
    env->GetByteArrayRegion(jPrompt, 0, (jsize)prompt.size(), reinterpret_cast<jbyte *>(prompt.data()));
    if (env->ExceptionCheck()) return;

    const int width = (int)jWidth;
    const int height = (int)jHeight;
    if (width <= 0 || height <= 0) {
        return;
    }

    jsize rgbLen = env->GetArrayLength(jRgb);
    jbyte* rgbBytes = env->GetByteArrayElements(jRgb, nullptr);
    const int64_t expected = (int64_t)width * (int64_t)height * 3;
    if (!rgbBytes || rgbLen != expected) {
        if (rgbBytes) env->ReleaseByteArrayElements(jRgb, rgbBytes, JNI_ABORT);
        return;
    }

    jobject callback = env->NewGlobalRef(jCallback);
    JavaVM* jvm = nullptr;
    env->GetJavaVM(&jvm);

    {
        std::lock_guard<std::mutex> lg(ctx->mu);
        if (ctx->running) {
            env->ReleaseByteArrayElements(jRgb, rgbBytes, JNI_ABORT);
            env->DeleteGlobalRef(callback);
            return;
        }
        ctx->running = true;
        ctx->abort.store(false);
    }

    // Copy RGB into std::vector so we can release JNI array immediately
    std::vector<unsigned char> rgb((unsigned char*)rgbBytes, (unsigned char*)rgbBytes + rgbLen);
    env->ReleaseByteArrayElements(jRgb, rgbBytes, JNI_ABORT);

    ctx->worker = new std::thread([jvm, ctx, prompt = std::move(prompt), jMaxTokens, callback, width, height, rgb = std::move(rgb)]() mutable {
        JNIEnv* tenv = nullptr;
        bool attached = false;
        jint stat = jvm->GetEnv((void**)&tenv, JNI_VERSION_1_6);
        if (stat == JNI_EDETACHED) {
            if (jvm->AttachCurrentThreadAsDaemon(&tenv, nullptr) != JNI_OK) {
                LOGE("JNI AttachCurrentThread failed");
                { std::lock_guard<std::mutex> lg(ctx->mu); ctx->running = false; }
                return;
            }
            attached = true;
        } else if (stat != JNI_OK || !tenv) {
            LOGE("JNI GetEnv returned unexpected status: %d", stat);
            { std::lock_guard<std::mutex> lg(ctx->mu); ctx->running = false; }
            return;
        }

        jclass  cls      = tenv->GetObjectClass(callback);
        jmethodID midTok  = tenv->GetMethodID(cls, "onToken",  "([B)V");
        jmethodID midDone = tenv->GetMethodID(cls, "onDone",   "()V");
        jmethodID midErr  = tenv->GetMethodID(cls, "onError",  "(Ljava/lang/String;)V");

        bool ok = false;

        do {
            ctx->n_past = 0;
            llama_memory_clear(llama_get_memory(ctx->ctx), true);
            llama_sampler_reset(ctx->smpl);

            // Ensure prompt contains the marker once
            std::string p(prompt);
            const char * marker = mtmd_default_marker();
            if (p.find(marker) == std::string::npos) {
                p = std::string(marker) + "\n" + p;
            }

            mtmd_input_text text;
            text.text = p.c_str();
            text.add_special = true;
            text.parse_special = true;

            mtmd_bitmap * bmp = mtmd_bitmap_init((uint32_t)width, (uint32_t)height, rgb.data());
            if (!bmp) {
                LOGE("mtmd_bitmap_init failed");
                break;
            }

            const mtmd_bitmap * bmps[1] = { bmp };
            mtmd_input_chunks * chunks = mtmd_input_chunks_init();
            int32_t tres = mtmd_tokenize(ctx->mtmd, chunks, &text, bmps, 1);
            mtmd_bitmap_free(bmp);
            if (tres != 0) {
                LOGE("mtmd_tokenize failed: %d", (int)tres);
                mtmd_input_chunks_free(chunks);
                break;
            }

            llama_pos new_n_past = 0;
            // Use the helper shipped with the pinned library. It owns its
            // batches, handles image positions and requests final logits.
            int32_t eres = mtmd_helper_eval_chunks(ctx->mtmd, ctx->ctx, chunks,
                ctx->n_past, 0, llama_n_batch(ctx->ctx), true, &new_n_past);
            mtmd_input_chunks_free(chunks);
            if (eres != 0) {
                LOGE("evalChunks failed: %d", (int)eres);
                break;
            }
            ctx->n_past = new_n_past;

            ok = generateReply(ctx, tenv, callback, midTok, jMaxTokens);
        } while (false);

        if (ok) {
            tenv->CallVoidMethod(callback, midDone);
        } else {
            jstring jerr = tenv->NewStringUTF("multimodal inference error");
            tenv->CallVoidMethod(callback, midErr, jerr);
            tenv->DeleteLocalRef(jerr);
        }
        tenv->DeleteGlobalRef(callback);

        if (attached) {
            jvm->DetachCurrentThread();
        }

        {
            std::lock_guard<std::mutex> lg(ctx->mu);
            ctx->running = false;
            ctx->n_past  = 0;
        }
    });

}

static void JNICALL nativeAbort(JNIEnv*, jclass, jlong jptr) {
    auto* ctx = reinterpret_cast<LlamaJniContext*>(jptr);
    if (!ctx) return;
    LOGI("abort");
    ctx->abort.store(true);
}

// JNI_OnLoad: register native methods
JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* jvm, void*) {
    JNIEnv* env = nullptr;
    if (jvm->GetEnv((void**)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    const char* cls = "com/aiyougame/companion/llm/LlamaEngineImpl";
    jclass c = env->FindClass(cls);
    if (!c) {
        __android_log_print(ANDROID_LOG_ERROR,"LlamaJni","FindClass: %s", cls);
        return JNI_ERR;
    }
    static const JNINativeMethod m[] = {
        {"nativeInitEngine",       "(Ljava/lang/String;Ljava/lang/String;)J",  (void*)nativeInitEngine},
        {"nativeFree",             "(J)V",                                      (void*)nativeFree},
        {"nativeGetChatTemplate",  "(J)Ljava/lang/String;",                    (void*)nativeGetChatTemplate},
        {"nativeGenerateStream",   "(J[BILcom/aiyougame/companion/llm/Utf8TokenReceiver;)V", (void*)nativeGenerateStream},
        {"nativeGenerateStreamWithMedia", "(J[B[BIIILcom/aiyougame/companion/llm/Utf8TokenReceiver;)V", (void*)nativeGenerateStreamWithMedia},
        {"nativeAbort",            "(J)V",                                      (void*)nativeAbort},
    };
    if (env->RegisterNatives(c, m, 6) < 0) {
        __android_log_print(ANDROID_LOG_ERROR,"LlamaJni","RegisterNatives failed");
        return JNI_ERR;
    }
    env->DeleteLocalRef(c);
    __android_log_print(ANDROID_LOG_INFO,"LlamaJni","JNI_OnLoad OK — 6 methods registered");
    return JNI_VERSION_1_6;
}

} // extern "C"
