#include <jni.h>
#include <tinyasr.h>
#ifdef HAVE_QWEN
#include <transcribe.h>
#endif
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

namespace {
struct Recognizer {
    tinyasr_models *tiny = nullptr;
#ifdef HAVE_QWEN
    transcribe_session *qwen = nullptr;
#endif

    ~Recognizer() {
        tinyasr_free(tiny);
#ifdef HAVE_QWEN
        transcribe_session_free(qwen);
#endif
    }

    std::string decode(const std::vector<float> &pcm) {
#ifdef HAVE_QWEN
        if (qwen) {
            transcribe_run_params params;
            transcribe_run_params_init(&params);
            params.language = "yue";
            params.timestamps = TRANSCRIBE_TIMESTAMPS_NONE;
            auto status = transcribe_run(qwen, pcm.data(), pcm.size(), &params);
            if (status != TRANSCRIBE_OK && status != TRANSCRIBE_ERR_OUTPUT_TRUNCATED &&
                status != TRANSCRIBE_ERR_OUTPUT_REPETITION) {
                throw std::runtime_error("Qwen Cantonese decode failed");
            }
            const char *text = transcribe_full_text(qwen);
            return text ? text : "";
        }
#endif
        char error[512] = {};
        std::unique_ptr<tinyasr_file, decltype(&tinyasr_file_free)> file(
            tinyasr_file_new(tiny, "yue", 4, error, sizeof error), tinyasr_file_free);
        if (!file) throw std::runtime_error(error);
        // Each ready piece is a JSON array of timed words. Preserve piece order
        // and let Android's JSON reader handle escaping and Unicode.
        std::string result = "[";
        auto drain = [&] {
            while (const char *piece = tinyasr_file_next(file.get())) {
                if (result.size() > 1) result += ',';
                result += piece;
            }
        };
        tinyasr_file_push(file.get(), pcm.data(), pcm.size());
        drain();
        tinyasr_file_finish(file.get());
        drain();
        return result + "]";
    }
};
} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_awcjack_dualquickime_voice_CantoneseRecognizer_open(
        JNIEnv *env, jobject, jstring path, jstring vad, jint threads) {
    try {
        auto rec = std::make_unique<Recognizer>();
        const char *model = env->GetStringUTFChars(path, nullptr);
        if (!model) return 0;
        if (vad) {
            const char *detector = env->GetStringUTFChars(vad, nullptr);
            if (!detector) {
                env->ReleaseStringUTFChars(path, model);
                return 0;
            }
            char error[512] = {};
            rec->tiny = tinyasr_load_file(model, detector, error, sizeof error);
            env->ReleaseStringUTFChars(vad, detector);
            env->ReleaseStringUTFChars(path, model);
            if (!rec->tiny) throw std::runtime_error(error);
            tinyasr_set_threads(rec->tiny, threads);
        } else {
#ifdef HAVE_QWEN
            transcribe_session_params params;
            transcribe_session_params_init(&params);
            params.n_threads = threads;
            params.n_ctx = 1024; // IME segments are capped at 30 seconds.
            auto status = transcribe_open(model, nullptr, &params, &rec->qwen);
            env->ReleaseStringUTFChars(path, model);
            if (status != TRANSCRIBE_OK) throw std::runtime_error("Cannot open Qwen Cantonese GGUF");
#else
            env->ReleaseStringUTFChars(path, model);
            throw std::runtime_error("Qwen Cantonese requires 64-bit Android");
#endif
        }
        return reinterpret_cast<jlong>(rec.release());
    } catch (const std::exception &e) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), e.what());
        return 0;
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_awcjack_dualquickime_voice_CantoneseRecognizer_decode(
        JNIEnv *env, jobject, jlong handle, jfloatArray samples) {
    try {
        std::vector<float> pcm(env->GetArrayLength(samples));
        env->GetFloatArrayRegion(samples, 0, pcm.size(), pcm.data());
        if (env->ExceptionCheck()) return nullptr;
        auto text = reinterpret_cast<Recognizer *>(handle)->decode(pcm);
        // JNI NewStringUTF expects modified UTF-8 and can corrupt rare HK characters.
        auto bytes = env->NewByteArray(text.size());
        if (bytes) env->SetByteArrayRegion(bytes, 0, text.size(), reinterpret_cast<const jbyte *>(text.data()));
        return bytes;
    } catch (const std::exception &e) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), e.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_awcjack_dualquickime_voice_CantoneseRecognizer_close(JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<Recognizer *>(handle);
}
