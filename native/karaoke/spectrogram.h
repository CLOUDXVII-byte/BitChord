/*
 * Complex STFT / inverse STFT for the karaoke separation model.
 *
 * MDX-Net does not read PCM: it reads the complex spectrogram of the mix and
 * returns the complex spectrogram of one stem. The tensor it expects is
 * [1, 4, dim_f, frames], where the four channels are the real and imaginary
 * halves of the left and right channels in that order, and dim_f is the
 * low-frequency crop of the FFT bins the model was trained on.
 *
 * Nothing here is a preference: the window, hop and bin crop have to match the
 * weights, so the caller passes them in rather than this file assuming them.
 * The defaults are MDX-Net's usual 6144/1024/2048, and the Kotlin side reads
 * the real values off the loaded model before calling in.
 *
 * Calls borrow their inputs only until they return and own all output. They are
 * reentrant and allocate; they belong on a worker thread, never the audio one.
 */

#pragma once

#include <cstddef>
#include <vector>

namespace bitchord::karaoke {

inline constexpr size_t kDefaultFft = 6144;
inline constexpr size_t kDefaultHop = 1024;
inline constexpr size_t kDefaultDimF = 2048;

inline constexpr size_t kChannels = 2;
inline constexpr size_t kTensorChannels = 4;

/**
 * Bin-major complex spectrogram, flattened so that channel c, bin b, frame f is
 * at `(c * dim_f + b) * frames + f`.
 *
 * That ordering is what the model's [1, 4, dim_f, frames] tensor wants, so the
 * Kotlin side hands the array straight to ONNX Runtime with no transpose.
 * Channels are L-real, L-imaginary, R-real, R-imaginary.
 */
struct ComplexSpectrogram {
  std::vector<float> values;
  size_t frames = 0;
  size_t dim_f = 0;
};

/**
 * Forward STFT of planar stereo PCM.
 *
 * `channels` must hold exactly two arrays of equal length. The signal is
 * reflect-padded by fft / 2 so frame f is centred on sample f * hop, matching
 * torch.stft(center=True, pad_mode="reflect"), and is left unnormalised like
 * torch.stft(normalized=False) -- the convention the trained weights expect.
 *
 * Returns an empty spectrogram (frames == 0) when the input is too short for a
 * single padded frame or the parameters are impossible; callers treat that as
 * "cannot separate this chunk" rather than as an error.
 */
ComplexSpectrogram ComputeStft(
  const std::vector<std::vector<float>>& channels,
  size_t fft = kDefaultFft,
  size_t hop = kDefaultHop,
  size_t dim_f = kDefaultDimF
);

/**
 * Inverse STFT back to planar stereo PCM of `output_frames` samples per
 * channel.
 *
 * `values` is the same bin-major [4][dim_f][frames] layout. Bins the forward
 * transform cropped are restored as zeroes, so a model that predicts only the
 * low band reconstructs only the band it saw -- which is why the caller crops
 * and re-inserts rather than relying on this to guess.
 *
 * Overlap-add is normalised per sample by the accumulated squared window, so
 * reconstruction is exact for any hop that covers the window and does not
 * depend on a COLA-compliant hop.
 */
std::vector<std::vector<float>> ComputeIstft(
  const std::vector<float>& values,
  size_t dim_f,
  size_t frames,
  size_t output_frames,
  size_t fft = kDefaultFft,
  size_t hop = kDefaultHop
);

/** Frame count a signal of `input_frames` samples produces for these parameters. */
size_t StftFrameCount(size_t input_frames, size_t fft, size_t hop);

}  // namespace bitchord::karaoke
