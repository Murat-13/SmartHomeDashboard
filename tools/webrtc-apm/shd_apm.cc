// Обёртка модуля обработки звука WebRTC (webrtc-audio-processing 2.1) для SmartHomeDashboard: второй движок эхоподавления.
// Кадры — 10 мс, 16 кГц, моно, 16 бит. Сборка — tools/webrtc-apm/build.sh.
#include <jni.h>

#include <webrtc/modules/audio_processing/include/audio_processing.h>

namespace {
const int kRate = 16000;
const int kFrame = kRate / 100;

struct Apm {
  rtc::scoped_refptr<webrtc::AudioProcessing> apm;
  webrtc::StreamConfig config{kRate, 1};
};
}  // namespace

extern "C" {

// noise: 0 — без шумоподавления, 1…4 — слабое, среднее, сильное, очень сильное. gain — автоусиление по речи (AGC2) с ограничителем.
JNIEXPORT jlong JNICALL Java_com_example_smarthomedashboard_WebRtcApm_create(JNIEnv*, jclass, jboolean echo, jint noise, jboolean highPass, jboolean gain) {
  auto* self = new Apm();
  self->apm = webrtc::AudioProcessingBuilder().Create();
  if (!self->apm) { delete self; return 0; }
  typedef webrtc::AudioProcessing::Config::NoiseSuppression Ns;
  webrtc::AudioProcessing::Config config;
  config.echo_canceller.enabled = echo;
  config.echo_canceller.mobile_mode = false;
  config.noise_suppression.enabled = noise > 0;
  config.noise_suppression.level = noise <= 1 ? Ns::kLow : noise == 2 ? Ns::kModerate : noise == 3 ? Ns::kHigh : Ns::kVeryHigh;
  config.high_pass_filter.enabled = highPass;
  config.gain_controller1.enabled = false;
  config.gain_controller2.enabled = gain;
  config.gain_controller2.adaptive_digital.enabled = gain;
  self->apm->ApplyConfig(config);
  return reinterpret_cast<jlong>(self);
}

// Опора (то, что сейчас играет динамик): один кадр.
JNIEXPORT jint JNICALL Java_com_example_smarthomedashboard_WebRtcApm_reverse(JNIEnv* env, jclass, jlong handle, jshortArray frame) {
  auto* self = reinterpret_cast<Apm*>(handle);
  if (!self || env->GetArrayLength(frame) < kFrame) return -1;
  jshort in[kFrame], out[kFrame];
  env->GetShortArrayRegion(frame, 0, kFrame, in);
  return self->apm->ProcessReverseStream(in, self->config, self->config, out);
}

// Вход (микрофон): один кадр, очищается на месте.
JNIEXPORT jint JNICALL Java_com_example_smarthomedashboard_WebRtcApm_process(JNIEnv* env, jclass, jlong handle, jshortArray frame) {
  auto* self = reinterpret_cast<Apm*>(handle);
  if (!self || env->GetArrayLength(frame) < kFrame) return -1;
  jshort in[kFrame], out[kFrame];
  env->GetShortArrayRegion(frame, 0, kFrame, in);
  int result = self->apm->ProcessStream(in, self->config, self->config, out);
  if (result == 0) env->SetShortArrayRegion(frame, 0, kFrame, out);
  return result;
}

// Показатели: [0] ослабление эха вычитанием, дБ; [1] вероятность остатка эха; [2] найденная задержка, мс. Нет значения — NaN.
JNIEXPORT void JNICALL Java_com_example_smarthomedashboard_WebRtcApm_stats(JNIEnv* env, jclass, jlong handle, jdoubleArray out) {
  auto* self = reinterpret_cast<Apm*>(handle);
  if (!self || env->GetArrayLength(out) < 3) return;
  const double nan = __builtin_nan("");
  webrtc::AudioProcessingStats stats = self->apm->GetStatistics();
  jdouble values[3] = {
      stats.echo_return_loss_enhancement ? *stats.echo_return_loss_enhancement : nan,
      stats.residual_echo_likelihood ? *stats.residual_echo_likelihood : nan,
      stats.delay_ms ? static_cast<double>(*stats.delay_ms) : nan,
  };
  env->SetDoubleArrayRegion(out, 0, 3, values);
}

JNIEXPORT void JNICALL Java_com_example_smarthomedashboard_WebRtcApm_destroy(JNIEnv*, jclass, jlong handle) {
  delete reinterpret_cast<Apm*>(handle);
}

}  // extern "C"
