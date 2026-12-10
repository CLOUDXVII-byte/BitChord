// JNI bridge to the karaoke separation front end.
//
// Planar in, planar out for the transform itself; the inverse returns
// interleaved stereo because that is the layout the audio processor mixes in.
// The tensor between the two is the model's own bin-major [4, dim_f, frames]
// layout, so nothing transposes on the Kotlin side.

#include <jni.h>

#include <vector>

#include "karaoke/spectrogram.h"

extern "C" {

JNIEXPORT jint JNICALL
Java_com_music_bitchord_playback_karaoke_KaraokeSpectrogram_nativeFrameCount(
    JNIEnv* /* env */,
    jclass /* clazz */,
    jint input_frames,
    jint fft,
    jint hop) {
  if (input_frames <= 0 || fft <= 0 || hop <= 0) return 0;
  return static_cast<jint>(bitchord::karaoke::StftFrameCount(
      static_cast<size_t>(input_frames), static_cast<size_t>(fft), static_cast<size_t>(hop)));
}

JNIEXPORT jfloatArray JNICALL
Java_com_music_bitchord_playback_karaoke_KaraokeSpectrogram_nativeStft(
    JNIEnv* env,
    jclass /* clazz */,
    jfloatArray left,
    jfloatArray right,
    jint fft,
    jint hop,
    jint dim_f) {
  if (left == nullptr || right == nullptr) return nullptr;
  const jsize left_count = env->GetArrayLength(left);
  const jsize right_count = env->GetArrayLength(right);

  std::vector<std::vector<float>> channels(2);
  channels[0].resize(static_cast<size_t>(left_count));
  channels[1].resize(static_cast<size_t>(right_count));
  if (left_count > 0) env->GetFloatArrayRegion(left, 0, left_count, channels[0].data());
  if (right_count > 0) env->GetFloatArrayRegion(right, 0, right_count, channels[1].data());

  const auto spectrogram = bitchord::karaoke::ComputeStft(
      channels,
      static_cast<size_t>(fft),
      static_cast<size_t>(hop),
      static_cast<size_t>(dim_f));

  const jsize produced = static_cast<jsize>(spectrogram.values.size());
  if (produced <= 0) return nullptr;
  jfloatArray result = env->NewFloatArray(produced);
  if (result == nullptr) return nullptr;
  env->SetFloatArrayRegion(result, 0, produced, spectrogram.values.data());
  return result;
}

JNIEXPORT jfloatArray JNICALL
Java_com_music_bitchord_playback_karaoke_KaraokeSpectrogram_nativeIstft(
    JNIEnv* env,
    jclass /* clazz */,
    jfloatArray values,
    jint dim_f,
    jint frames,
    jint output_frames,
    jint fft,
    jint hop) {
  if (values == nullptr) return nullptr;
  const jsize count = env->GetArrayLength(values);
  if (count <= 0) return nullptr;

  std::vector<float> spectrum(static_cast<size_t>(count));
  env->GetFloatArrayRegion(values, 0, count, spectrum.data());

  const auto pcm = bitchord::karaoke::ComputeIstft(
      spectrum,
      static_cast<size_t>(dim_f),
      static_cast<size_t>(frames),
      static_cast<size_t>(output_frames),
      static_cast<size_t>(fft),
      static_cast<size_t>(hop));
  if (pcm.size() != 2) return nullptr;

  const auto length = static_cast<size_t>(output_frames);
  std::vector<float> interleaved(length * 2);
  for (size_t index = 0; index < length; ++index) {
    interleaved[index * 2] = pcm[0][index];
    interleaved[index * 2 + 1] = pcm[1][index];
  }

  jfloatArray result = env->NewFloatArray(static_cast<jsize>(interleaved.size()));
  if (result == nullptr) return nullptr;
  env->SetFloatArrayRegion(result, 0, static_cast<jsize>(interleaved.size()), interleaved.data());
  return result;
}

}  // extern "C"
