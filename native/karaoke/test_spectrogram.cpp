// Host-side check of the karaoke STFT front end.
//
// The Android build compiles this file's subject into libbitchord_analysis,
// where it cannot be run without a device. Everything here is plain C++ with
// no Android dependency, so it is compiled and run on the build host instead:
//
//   g++ -std=c++17 -O2 -I native native/karaoke/spectrogram.cpp \
//       native/karaoke/test_spectrogram.cpp -o /tmp/karaoke_spectrogram_test
//   /tmp/karaoke_spectrogram_test
//
// The interesting property is exact reconstruction: forward then inverse must
// return the input, because the separation path is only transparent when the
// listener has no model or karaoke is off, and a rounding error there would be
// audible as a constant hiss over every song.

#include <cmath>
#include <cstdio>
#include <random>
#include <vector>

#include "karaoke/spectrogram.h"

namespace {

int failures = 0;

void Check(bool condition, const char* what) {
  if (condition) {
    std::printf("  ok   %s\n", what);
  } else {
    std::printf("  FAIL %s\n", what);
    ++failures;
  }
}

std::vector<std::vector<float>> Noise(size_t frames, unsigned seed) {
  std::mt19937 generator(seed);
  std::uniform_real_distribution<float> distribution(-0.5f, 0.5f);
  std::vector<std::vector<float>> channels(2, std::vector<float>(frames));
  for (auto& channel : channels) {
    for (auto& sample : channel) sample = distribution(generator);
  }
  return channels;
}

double Rms(const std::vector<float>& values, size_t from, size_t to) {
  double sum = 0.0;
  for (size_t index = from; index < to; ++index) sum += static_cast<double>(values[index]) * values[index];
  return to > from ? std::sqrt(sum / static_cast<double>(to - from)) : 0.0;
}

void RoundTripIsExact() {
  std::printf("round trip (full band)\n");
  constexpr size_t kFrames = 44100;
  constexpr size_t kFft = 6144;
  constexpr size_t kHop = 1024;
  const auto input = Noise(kFrames, 7);
  const auto spectrogram = bitchord::karaoke::ComputeStft(input, kFft, kHop, kFft / 2 + 1);
  Check(spectrogram.frames == kFrames / kHop + 1, "frame count matches torch");
  const auto output = bitchord::karaoke::ComputeIstft(
    spectrogram.values, spectrogram.dim_f, spectrogram.frames, kFrames, kFft, kHop
  );

  double worst = 0.0;
  for (size_t channel = 0; channel < 2; ++channel) {
    for (size_t index = 0; index < kFrames; ++index) {
      worst = std::max(worst, std::abs(static_cast<double>(output[channel][index]) - input[channel][index]));
    }
  }
  std::printf("       worst sample error %.3e\n", worst);
  Check(worst < 1e-4, "reconstruction error below 1e-4");
}

void SineLandsInItsBin() {
  std::printf("sine bin placement\n");
  constexpr size_t kFrames = 6144 * 2;
  constexpr size_t kFft = 6144;
  constexpr size_t kHop = 1024;
  constexpr double kRate = 44100.0;
  constexpr double kTone = 440.0;
  std::vector<std::vector<float>> input(2, std::vector<float>(kFrames));
  for (size_t index = 0; index < kFrames; ++index) {
    const auto value = static_cast<float>(0.5 * std::sin(2.0 * M_PI * kTone * index / kRate));
    input[0][index] = value;
    input[1][index] = value;
  }
  const auto spectrogram = bitchord::karaoke::ComputeStft(input, kFft, kHop, kFft / 2 + 1);
  const size_t middle = spectrogram.frames / 2;
  size_t peak = 0;
  double peak_value = 0.0;
  for (size_t bin = 0; bin < spectrogram.dim_f; ++bin) {
    const double real = spectrogram.values[(0 * spectrogram.dim_f + bin) * spectrogram.frames + middle];
    const double imaginary = spectrogram.values[(1 * spectrogram.dim_f + bin) * spectrogram.frames + middle];
    const double magnitude = std::hypot(real, imaginary);
    if (magnitude > peak_value) {
      peak_value = magnitude;
      peak = bin;
    }
  }
  const auto expected = static_cast<size_t>(std::lround(kTone * kFft / kRate));
  std::printf("       peak bin %zu, expected %zu\n", peak, expected);
  Check(peak + 1 >= expected && peak <= expected + 1, "tone lands in its bin");
}

void CroppedBandKeepsEnergy() {
  std::printf("cropped band\n");
  constexpr size_t kFrames = 44100;
  constexpr size_t kFft = 6144;
  constexpr size_t kHop = 1024;
  constexpr size_t kDimF = 2048;
  const auto input = Noise(kFrames, 11);
  const auto spectrogram = bitchord::karaoke::ComputeStft(input, kFft, kHop, kDimF);
  Check(spectrogram.values.size() == 4 * kDimF * spectrogram.frames, "tensor is [4, dim_f, frames]");
  const auto output = bitchord::karaoke::ComputeIstft(
    spectrogram.values, kDimF, spectrogram.frames, kFrames, kFft, kHop
  );
  const double input_rms = Rms(input[0], 0, kFrames);
  const double output_rms = Rms(output[0], 0, kFrames);
  std::printf("       input rms %.4f, band rms %.4f\n", input_rms, output_rms);
  Check(output_rms > 0.05 && output_rms < input_rms, "low band survives, high band is cropped");
  Check(std::isfinite(output[0][kFrames / 2]), "output is finite");
}

void ShortInputIsRefused() {
  std::printf("degenerate input\n");
  std::vector<std::vector<float>> tiny(2, std::vector<float>(16, 0.1f));
  Check(bitchord::karaoke::ComputeStft(tiny, 6144, 1024, 2048).frames == 0, "too-short input refused");
  std::vector<std::vector<float>> mono(1, std::vector<float>(44100, 0.1f));
  Check(bitchord::karaoke::ComputeStft(mono, 6144, 1024, 2048).frames == 0, "mono refused");
  Check(
    bitchord::karaoke::ComputeStft(Noise(44100, 1), 6144, 1024, 4000).frames == 0,
    "bin crop larger than the spectrum refused"
  );
}

}  // namespace

int main() {
  RoundTripIsExact();
  SineLandsInItsBin();
  CroppedBandKeepsEnergy();
  ShortInputIsRefused();
  std::printf(failures == 0 ? "\nall checks passed\n" : "\n%d check(s) failed\n", failures);
  return failures == 0 ? 0 : 1;
}
