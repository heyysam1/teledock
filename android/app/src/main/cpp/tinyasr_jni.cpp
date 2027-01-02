/* JNI bridge: com.teledock.app.voice.TinyAsrNative -> TinyASR C API.
 * Handles are raw pointers as jlong; Kotlin owns their lifetime and
 * frees every handle exactly once. All calls block, so Kotlin only
 * calls them from a background thread. */
#include <jni.h>

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include "tinyasr_c_api.h"

namespace {

std::string toStdString(JNIEnv *env, jstring value) {
    if (value == nullptr) return "";
    const char *chars = env->GetStringUTFChars(value, nullptr);
    std::string out = chars == nullptr ? "" : chars;
    if (chars != nullptr) env->ReleaseStringUTFChars(value, chars);
    return out;
}

void setError(JNIEnv *env, jobjectArray error, const char *message) {
    if (error == nullptr || env->GetArrayLength(error) == 0) return;
    env->SetObjectArrayElement(
        error, 0, env->NewStringUTF(message == nullptr ? "" : message));
}

std::vector<unsigned char> readFile(const std::string &path) {
    std::vector<unsigned char> bytes;
    FILE *file = std::fopen(path.c_str(), "rb");
    if (file == nullptr) return bytes;
    unsigned char buffer[64 * 1024];
    size_t read;
    while ((read = std::fread(buffer, 1, sizeof(buffer), file)) > 0) {
        bytes.insert(bytes.end(), buffer, buffer + read);
    }
    std::fclose(file);
    return bytes;
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_teledock_app_voice_TinyAsrNative_version(JNIEnv *, jobject) {
    return tinyasr_version();
}

JNIEXPORT jlong JNICALL
Java_com_teledock_app_voice_TinyAsrNative_loadModel(
    JNIEnv *env, jobject, jstring model_path, jstring vad_path,
    jint threads, jobjectArray error) {
    char err[512] = {0};
    tinyasr_models *models = tinyasr_load_file(
        toStdString(env, model_path).c_str(),
        toStdString(env, vad_path).c_str(), err, sizeof(err));
    if (models == nullptr) {
        setError(env, error, err);
        return 0;
    }
    if (threads > 0) tinyasr_set_threads(models, threads);
    return reinterpret_cast<jlong>(models);
}

JNIEXPORT void JNICALL
Java_com_teledock_app_voice_TinyAsrNative_freeModel(JNIEnv *, jobject,
                                                    jlong handle) {
    tinyasr_free(reinterpret_cast<tinyasr_models *>(handle));
}

JNIEXPORT jlong JNICALL
Java_com_teledock_app_voice_TinyAsrNative_sessionNew(
    JNIEnv *env, jobject, jlong model_handle, jstring language,
    jobjectArray error) {
    char err[512] = {0};
    tinyasr_session *session = tinyasr_session_new(
        reinterpret_cast<tinyasr_models *>(model_handle),
        toStdString(env, language).c_str(), nullptr, 0, 0, err,
        sizeof(err));
    if (session == nullptr) {
        setError(env, error, err);
        return 0;
    }
    return reinterpret_cast<jlong>(session);
}

JNIEXPORT jstring JNICALL
Java_com_teledock_app_voice_TinyAsrNative_sessionPush(
    JNIEnv *env, jobject, jlong session_handle, jfloatArray pcm) {
    auto *session = reinterpret_cast<tinyasr_session *>(session_handle);
    if (session == nullptr || pcm == nullptr) {
        return env->NewStringUTF("[]");
    }
    const jsize count = env->GetArrayLength(pcm);
    jfloat *samples = env->GetFloatArrayElements(pcm, nullptr);
    const char *json = tinyasr_session_push(
        session, samples, static_cast<size_t>(count));
    // Copy before releasing: the JSON is owned by the session and only
    // valid until the next call on it.
    jstring out = env->NewStringUTF(json == nullptr ? "[]" : json);
    env->ReleaseFloatArrayElements(pcm, samples, JNI_ABORT);
    return out;
}

JNIEXPORT jstring JNICALL
Java_com_teledock_app_voice_TinyAsrNative_sessionFinish(
    JNIEnv *env, jobject, jlong session_handle) {
    auto *session = reinterpret_cast<tinyasr_session *>(session_handle);
    if (session == nullptr) return env->NewStringUTF("[]");
    const char *json = tinyasr_session_finish(session);
    return env->NewStringUTF(json == nullptr ? "[]" : json);
}

JNIEXPORT void JNICALL
Java_com_teledock_app_voice_TinyAsrNative_sessionFree(JNIEnv *, jobject,
                                                      jlong handle) {
    tinyasr_session_free(reinterpret_cast<tinyasr_session *>(handle));
}

JNIEXPORT jstring JNICALL
Java_com_teledock_app_voice_TinyAsrNative_detectLanguage(
    JNIEnv *env, jobject, jstring lid_path, jstring vad_path,
    jfloatArray pcm, jstring candidates, jfloatArray probability) {
    std::vector<unsigned char> lid_bytes =
        readFile(toStdString(env, lid_path));
    std::vector<unsigned char> vad_bytes =
        readFile(toStdString(env, vad_path));
    if (lid_bytes.empty() || pcm == nullptr) return nullptr;
    TinylidModel *lid = tinylid_load(lid_bytes.data(), lid_bytes.size());
    if (lid == nullptr) return nullptr;
    if (!vad_bytes.empty()) {
        tinylid_set_vad(lid, vad_bytes.data(), vad_bytes.size());
    }
    const jsize count = env->GetArrayLength(pcm);
    jfloat *samples = env->GetFloatArrayElements(pcm, nullptr);
    char lang[32] = {0};
    float p = 0.0f;
    const int heard = tinylid_detect(
        lid, samples, static_cast<size_t>(count),
        toStdString(env, candidates).c_str(), lang, sizeof(lang), &p);
    env->ReleaseFloatArrayElements(pcm, samples, JNI_ABORT);
    tinylid_free(lid);
    if (probability != nullptr && env->GetArrayLength(probability) > 0) {
        env->SetFloatArrayRegion(probability, 0, 1, &p);
    }
    if (heard != 1 || lang[0] == '\0') return nullptr;
    return env->NewStringUTF(lang);
}

}  // extern "C"
