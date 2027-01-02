/* Minimal declarations for the TinyASR C API functions Tele Dock calls.
 *
 * TinyASR is Telegram's on-device speech recognizer (Apache 2.0):
 * https://github.com/dkaraush/tinyasr — build libtinyasr.a with
 *   cargo build --release --features c-api --target aarch64-linux-android
 * (see tools/build-tinyasr-android.sh) and drop it in
 * cpp/prebuilt/arm64-v8a/. When upstream headers are available, prefer
 * them over this file: signatures here follow upstream INTEGRATION.md
 * (models on Hugging Face: TelegramMessenger/TinyASR) and must be
 * re-checked against include/tinyasr.h / include/tinylid.h on upgrade.
 */
#ifndef TELEDOCK_TINYASR_C_API_H
#define TELEDOCK_TINYASR_C_API_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct tinyasr_models tinyasr_models;
typedef struct tinyasr_session tinyasr_session;
typedef struct TinylidModel TinylidModel;

/* Lowest models.json "version" this library may load is compared
 * against this value: entry.version <= tinyasr_version(). */
int tinyasr_version(void);

/* Load an unpacked .tzf pack + unpacked silero_vad.onnx. NULL on
 * error, with a message in err. Keep loaded between recognitions
 * (~120 MiB RAM); free with tinyasr_free. */
tinyasr_models *tinyasr_load_file(const char *model_path,
                                  const char *vad_path,
                                  char *err, size_t err_len);
void tinyasr_set_threads(tinyasr_models *models, int threads);
void tinyasr_free(tinyasr_models *models);

/* Live dictation in exactly one language code ("bn", "en", ...).
 * push/finish return a JSON array of events (commit/partial/replace/
 * eou), owned by the session and valid until the next call on it.
 * Audio is mono 16 kHz float in [-1, 1]. Calls block: background
 * thread only. */
tinyasr_session *tinyasr_session_new(tinyasr_models *models,
                                     const char *language,
                                     const char *context,
                                     int beam, int flags,
                                     char *err, size_t err_len);
const char *tinyasr_session_push(tinyasr_session *session,
                                 const float *pcm, size_t samples);
const char *tinyasr_session_finish(tinyasr_session *session);
void tinyasr_session_free(tinyasr_session *session);

/* Spoken-language identification (tinylid.bin, unpacked). detect takes
 * a comma-separated candidate list ("bn,en"), writes the chosen code
 * and its probability, returns 1 on speech, 0 on no speech. */
TinylidModel *tinylid_load(const unsigned char *bytes, size_t len);
void tinylid_set_vad(TinylidModel *lid, const unsigned char *bytes,
                     size_t len);
void tinylid_set_threads(TinylidModel *lid, int threads);
int tinylid_detect(TinylidModel *lid, const float *pcm, size_t samples,
                   const char *candidates, char *lang, size_t lang_len,
                   float *probability);
void tinylid_free(TinylidModel *lid);

#ifdef __cplusplus
}
#endif

#endif
