// SPDX-License-Identifier: GPL-3.0-or-later
#include "FactoryImpulse.h"
#include <fstream>
#include <memory>

#define DR_FLAC_NO_STDIO
#define DR_FLAC_NO_OGG
#define DR_FLAC_IMPLEMENTATION
#include <dr_flac.h>

SurgeStorage::AudioFileInput decodeFactoryImpulse(const fs::path &path)
{
    std::ifstream stream(path, std::ios::binary | std::ios::ate);
    const auto length = stream.tellg();
    if (length <= 0 || length > 64 * 1024 * 1024)
        return {};
    std::vector<char> bytes(static_cast<size_t>(length));
    stream.seekg(0);
    if (!stream.read(bytes.data(), length))
        return {};
    std::unique_ptr<drflac, decltype(&drflac_close)> decoder(
        drflac_open_memory(bytes.data(), bytes.size(), nullptr), drflac_close);
    if (!decoder || !decoder->sampleRate || !decoder->totalPCMFrameCount ||
        decoder->totalPCMFrameCount > 8 * 1024 * 1024 || decoder->channels < 1 ||
        decoder->channels > 2)
        return {};
    const size_t count = decoder->totalPCMFrameCount;
    std::vector<float> interleaved(count * decoder->channels);
    if (drflac_read_pcm_frames_f32(decoder.get(), count, interleaved.data()) != count)
        return {};
    std::vector<std::vector<float>> channels(decoder->channels);
    for (size_t channel = 0; channel < channels.size(); ++channel)
    {
        auto &samples = channels[channel];
        samples.resize(count);
        for (size_t frame = 0; frame < count; ++frame)
            samples[frame] = interleaved[frame * channels.size() + channel];
    }
    return {decoder->sampleRate, std::move(channels)};
}
