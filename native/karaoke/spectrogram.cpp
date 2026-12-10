#include "karaoke/spectrogram.h"

#include <algorithm>
#include <cmath>
#include <complex>
#include <map>
#include <memory>
#include <mutex>
#include <vector>

namespace bitchord::karaoke {
namespace {

constexpr double kPi = 3.14159265358979323846;

bool IsPowerOfTwo(size_t value) { return value != 0 && (value & (value - 1)) == 0; }

size_t NextPowerOfTwo(size_t value) {
  size_t power = 1;
  while (power < value) power <<= 1;
  return power;
}

/**
 * Iterative radix-2 transform, unscaled in both directions.
 *
 * Same shape as the analyzer's private copy: every translation unit in this
 * tree carries its own rather than sharing one, which keeps each front end
 * self-contained and independently testable.
 */
void Radix2(std::vector<std::complex<double>>& values, bool inverse) {
  const size_t size = values.size();
  for (size_t index = 1, swapped = 0; index < size; ++index) {
    size_t bit = size >> 1;
    for (; swapped & bit; bit >>= 1) swapped ^= bit;
    swapped ^= bit;
    if (index < swapped) std::swap(values[index], values[swapped]);
  }
  for (size_t length = 2; length <= size; length <<= 1) {
    const double angle = (inverse ? 2.0 : -2.0) * kPi / static_cast<double>(length);
    const std::complex<double> root(std::cos(angle), std::sin(angle));
    for (size_t start = 0; start < size; start += length) {
      std::complex<double> weight(1.0, 0.0);
      for (size_t offset = 0; offset < length / 2; ++offset) {
        const auto even = values[start + offset];
        const auto odd = values[start + offset + length / 2] * weight;
        values[start + offset] = even + odd;
        values[start + offset + length / 2] = even - odd;
        weight *= root;
      }
    }
  }
}

/**
 * Bluestein's chirp-z plan for one transform length.
 *
 * The separation model's window is 6144 samples -- 2^11 * 3 -- which a radix-2
 * transform cannot take, and the other common MDX-Net export uses 7680. Rather
 * than write a mixed-radix kernel per size, every non-power-of-two length is
 * mapped onto a power-of-two convolution, which is one code path for any size.
 */
struct BluesteinPlan {
  size_t length = 0;
  size_t convolution = 0;
  std::vector<std::complex<double>> chirp;   // exp(-i * pi * k^2 / n)
  std::vector<std::complex<double>> kernel;  // FFT of the mirrored chirp
};

const BluesteinPlan& PlanFor(size_t length) {
  static std::mutex mutex;
  static std::map<size_t, std::unique_ptr<BluesteinPlan>> plans;
  std::lock_guard<std::mutex> guard(mutex);
  const auto found = plans.find(length);
  if (found != plans.end()) return *found->second;

  auto plan = std::make_unique<BluesteinPlan>();
  plan->length = length;
  plan->convolution = NextPowerOfTwo(2 * length - 1);
  plan->chirp.resize(length);
  for (size_t index = 0; index < length; ++index) {
    // k^2 mod 2n keeps the phase argument small enough to stay accurate.
    const size_t square = (index * index) % (2 * length);
    const double angle = kPi * static_cast<double>(square) / static_cast<double>(length);
    plan->chirp[index] = std::complex<double>(std::cos(angle), -std::sin(angle));
  }
  std::vector<std::complex<double>> kernel(plan->convolution, {0.0, 0.0});
  kernel[0] = std::conj(plan->chirp[0]);
  for (size_t index = 1; index < length; ++index) {
    kernel[index] = std::conj(plan->chirp[index]);
    kernel[plan->convolution - index] = std::conj(plan->chirp[index]);
  }
  Radix2(kernel, false);
  plan->kernel = std::move(kernel);

  const auto& inserted = *plan;
  plans[length] = std::move(plan);
  return inserted;
}

/** Forward transform of [values] (length n) in place, unscaled. */
void Forward(std::vector<std::complex<double>>& values) {
  const size_t length = values.size();
  if (IsPowerOfTwo(length)) {
    Radix2(values, false);
    return;
  }
  const BluesteinPlan& plan = PlanFor(length);
  const size_t convolution = plan.convolution;
  std::vector<std::complex<double>> work(convolution, {0.0, 0.0});
  for (size_t index = 0; index < length; ++index) work[index] = values[index] * plan.chirp[index];
  Radix2(work, false);
  for (size_t index = 0; index < convolution; ++index) work[index] *= plan.kernel[index];
  Radix2(work, true);
  const double scale = 1.0 / static_cast<double>(convolution);
  for (size_t index = 0; index < length; ++index) values[index] = work[index] * scale * plan.chirp[index];
}

/** Inverse transform of [values] (length n) in place, scaled by 1/n. */
void Inverse(std::vector<std::complex<double>>& values) {
  for (auto& value : values) value = std::conj(value);
  Forward(values);
  const double scale = 1.0 / static_cast<double>(values.size());
  for (auto& value : values) value = std::conj(value) * scale;
}

/** Periodic Hann, matching torch.hann_window(periodic=True): divisor n, not n - 1. */
std::vector<double> HannWindow(size_t size) {
  std::vector<double> window(size);
  for (size_t index = 0; index < size; ++index) {
    window[index] = 0.5 - 0.5 * std::cos(2.0 * kPi * static_cast<double>(index) / static_cast<double>(size));
  }
  return window;
}

/** Reflect padding of [input] by [pad] on both sides, torch's default for stft. */
std::vector<double> ReflectPad(const std::vector<float>& input, size_t pad) {
  const size_t length = input.size();
  std::vector<double> padded;
  padded.reserve(length + 2 * pad);
  for (size_t index = pad; index >= 1; --index) padded.push_back(input[index]);
  for (float value : input) padded.push_back(value);
  for (size_t index = 1; index <= pad; ++index) padded.push_back(input[length - 1 - index]);
  return padded;
}

bool ParametersValid(size_t fft, size_t hop, size_t dim_f) {
  if (fft == 0 || hop == 0 || dim_f == 0) return false;
  if (dim_f > fft / 2 + 1) return false;
  return true;
}

}  // namespace

size_t StftFrameCount(size_t input_frames, size_t fft, size_t hop) {
  if (fft == 0 || hop == 0) return 0;
  // With centre padding of fft / 2 on both sides the padded length less one
  // window is exactly the input length, so this is the torch frame count.
  return input_frames / hop + 1;
}

ComplexSpectrogram ComputeStft(
  const std::vector<std::vector<float>>& channels,
  size_t fft,
  size_t hop,
  size_t dim_f
) {
  ComplexSpectrogram result;
  if (!ParametersValid(fft, hop, dim_f)) return result;
  if (channels.size() != kChannels) return result;
  const size_t length = channels.front().size();
  if (channels[1].size() != length) return result;
  const size_t pad = fft / 2;
  if (length <= pad) return result;

  const size_t frames = StftFrameCount(length, fft, hop);
  if (frames == 0) return result;

  const auto window = HannWindow(fft);
  result.frames = frames;
  result.dim_f = dim_f;
  result.values.assign(kTensorChannels * dim_f * frames, 0.0f);

  std::vector<std::complex<double>> spectrum(fft);
  for (size_t channel = 0; channel < kChannels; ++channel) {
    const auto padded = ReflectPad(channels[channel], pad);
    const size_t real_channel = channel * 2;
    for (size_t frame = 0; frame < frames; ++frame) {
      const size_t start = frame * hop;
      for (size_t index = 0; index < fft; ++index) {
        spectrum[index] = std::complex<double>(padded[start + index] * window[index], 0.0);
      }
      Forward(spectrum);
      for (size_t bin = 0; bin < dim_f; ++bin) {
        result.values[(real_channel * dim_f + bin) * frames + frame] = static_cast<float>(spectrum[bin].real());
        result.values[((real_channel + 1) * dim_f + bin) * frames + frame] = static_cast<float>(spectrum[bin].imag());
      }
    }
  }
  return result;
}

std::vector<std::vector<float>> ComputeIstft(
  const std::vector<float>& values,
  size_t dim_f,
  size_t frames,
  size_t output_frames,
  size_t fft,
  size_t hop
) {
  std::vector<std::vector<float>> result(kChannels, std::vector<float>(output_frames, 0.0f));
  if (!ParametersValid(fft, hop, dim_f) || frames == 0 || output_frames == 0) return result;
  const size_t expected = kTensorChannels * dim_f * frames;
  if (values.size() < expected) return result;

  const size_t pad = fft / 2;
  const size_t padded_length = (frames - 1) * hop + fft;
  if (padded_length < pad + output_frames) return result;

  const auto window = HannWindow(fft);
  std::vector<double> accumulated(padded_length, 0.0);
  std::vector<double> weight(padded_length, 0.0);
  std::vector<std::complex<double>> spectrum(fft);

  for (size_t channel = 0; channel < kChannels; ++channel) {
    std::fill(accumulated.begin(), accumulated.end(), 0.0);
    std::fill(weight.begin(), weight.end(), 0.0);
    const size_t real_channel = channel * 2;
    for (size_t frame = 0; frame < frames; ++frame) {
      std::fill(spectrum.begin(), spectrum.end(), std::complex<double>(0.0, 0.0));
      for (size_t bin = 0; bin < dim_f; ++bin) {
        spectrum[bin] = std::complex<double>(
          values[(real_channel * dim_f + bin) * frames + frame],
          values[((real_channel + 1) * dim_f + bin) * frames + frame]
        );
      }
      // The upper half of the spectrum is conjugate-symmetric; reconstruct it
      // so the inverse transform sees a real signal.
      for (size_t bin = dim_f; bin <= fft / 2; ++bin) spectrum[bin] = std::complex<double>(0.0, 0.0);
      for (size_t bin = 1; bin < fft / 2; ++bin) {
        spectrum[fft - bin] = std::conj(spectrum[bin]);
      }
      Inverse(spectrum);
      const size_t start = frame * hop;
      for (size_t index = 0; index < fft; ++index) {
        accumulated[start + index] += spectrum[index].real() * window[index];
        weight[start + index] += window[index] * window[index];
      }
    }
    auto& out = result[channel];
    for (size_t index = 0; index < output_frames; ++index) {
      const size_t at = pad + index;
      const double scale = weight[at];
      out[index] = scale > 1e-9 ? static_cast<float>(accumulated[at] / scale) : 0.0f;
    }
  }
  return result;
}

}  // namespace bitchord::karaoke
