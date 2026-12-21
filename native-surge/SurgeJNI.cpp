// SPDX-License-Identifier: GPL-3.0-or-later
#include <jni.h>

#include <algorithm>
#include <array>
#include <cctype>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <memory>
#include <mutex>
#include <numbers>
#include <stdexcept>
#include <string>
#include <unordered_map>
#include <vector>

#include "SurgeSynthesizer.h"
#include "Oscillator.h"
#include "FxPresetAndClipboardManager.h"
#include "ModulatorPresetManager.h"
#include "FactoryImpulse.h"
#include <sst/filters.h>
#include "PatchFileHeaderStructs.h"
#include "FormulaModulationHelper.h"
#include "MSEGModulationHelper.h"
#include "WavetableScriptEvaluator.h"
#include "LFOModulationSource.h"
#include <pffft.h>
#include "sst/basic-blocks/mechanics/endian-ops.h"

namespace
{
using namespace pffft;
constexpr int maxEvents = 256;
constexpr int maxFrames = 256;
static_assert(BLOCK_SIZE == 32);

struct Event
{
    jint frame, status, data1, data2;
};
static_assert(sizeof(Event) == 16);

struct TimedEvent : Event
{
    jint noteId = -1;
};

std::filesystem::path readPath(JNIEnv *env, jstring value)
{
    const auto length = value ? env->GetStringLength(value) : 0;
    if (length == 0)
        throw std::invalid_argument("Expected a nonempty path");
    std::vector<jchar> chars(length);
    env->GetStringRegion(value, 0, length, chars.data());
    std::u16string path(chars.begin(), chars.end());
    if (path.find(u'\0') != std::u16string::npos)
        throw std::invalid_argument("Invalid path");
    return std::filesystem::path(path);
}

void *directBuffer(JNIEnv *env, jobject buffer, jlong bytes)
{
    if (!buffer || env->GetDirectBufferCapacity(buffer) < bytes)
        throw std::invalid_argument("Expected a direct ByteBuffer with sufficient capacity");
    auto data = env->GetDirectBufferAddress(buffer);
    if (!data && bytes)
        throw std::invalid_argument("Inaccessible direct ByteBuffer");
    return data;
}

struct Host final : SurgeSynthesizer::PluginLayer
{
    void surgeParameterUpdated(const SurgeSynthesizer::ID &, float) override {}
    void surgeMacroUpdated(long, float) override {}
};

struct Engine
{
    Host host;
    SurgeSynthesizer synth;
    uint64_t cursor = 0;
    float block[BLOCK_SIZE][2]{};
    // Up to 31 one-frame calls can queue events before the next block.
    std::array<TimedEvent, (BLOCK_SIZE - 1) * maxEvents> deferred;
    static constexpr int historyFrames = 4096;
    float history[historyFrames][2]{};
    std::unique_ptr<PFFFT_Setup, decltype(&pffft_destroy_setup)> fft{nullptr, pffft_destroy_setup};
    int fftFrames = 0;
    int pending = 0;
    bool copiedOscillator = false;
    std::vector<fs::path> modulatorFiles;

    const std::vector<fs::path> &modulatorPresets()
    {
        if (modulatorFiles.empty())
        {
            auto &storage = synth.storage;
            using ScanMode = Surge::Storage::ModulatorPreset::PresetScanMode;
            auto categories = storage.modulatorPreset->getPresets(&storage, ScanMode::FactoryOnly);
            std::vector<fs::path> files;
            for (const auto &category : categories)
                for (const auto &preset : category.presets)
                    files.push_back(preset.path);
            std::sort(files.begin(), files.end());
            modulatorFiles = std::move(files);
        }
        return modulatorFiles;
    }

    Engine(int rate, const std::filesystem::path &data) : synth(&host, data.u8string())
    {
        synth.setSamplerate(rate);
        synth.storage.load_audio_file = [this](const std::string &name) {
            auto path = synth.storage.resolvePathTokens(fs::u8path(name));
            for (const auto &entry : synth.storage.ir_list)
                if (entry.path == path)
                    return decodeFactoryImpulse(entry.path);
            return SurgeStorage::AudioFileInput{};
        };
        synth.time_data.tempo = 120;
        synth.time_data.ppqPos = 0;
        synth.time_data.isPlaying = true;
        synth.transportRunning = true;
        synth.process_input = false;
        synth.resetStateFromTimeData();
    }

    bool completePatch(const std::filesystem::path &path)
    {
        // The engine assumes complete reads of the FXP header and payload.
        std::ifstream input(path, std::ios::binary);
        sst::io::fxChunkSetCustom header{};
        if (!input.read(reinterpret_cast<char *>(&header), sizeof(header)))
            return false;
        const auto bytes = sst::basic_blocks::mechanics::endian_read_int32BE(header.chunkSize);
        input.seekg(0, std::ios::end);
        if (bytes < static_cast<int>(sizeof(sst::io::patch_header)) ||
            input.tellg() != static_cast<std::streamoff>(sizeof(header)) + bytes)
            return false;
        return true;
    }

    void resetBuffers()
    {
        pending = 0;
        cursor = 0;
        std::memset(history, 0, sizeof(history));
    }

    bool loadPatch(const std::filesystem::path &path)
    {
        if (!completePatch(path) ||
            !synth.loadPatchByPath(path.u8string().c_str(), -1, path.stem().u8string().c_str()))
            return false;
        resetBuffers();
        return true;
    }

    Parameter &slot(int index)
    {
        const auto &params = synth.storage.getPatch().param_ptr;
        if (index < 0 || static_cast<size_t>(index) >= params.size())
            throw std::invalid_argument("Surge parameter index out of bounds");
        return *params[index];
    }

    SurgeSynthesizer::ID parameter(int index) { return synth.idForParameter(&slot(index)); }

    void dispatch(const TimedEvent &event)
    {
        // This host has no CLAP note-end subscriber.
        synth.doNotifyEndedNote = false;
        const char channel = static_cast<char>(event.status & 15);
        const char key = static_cast<char>(event.data1);
        const char velocity = static_cast<char>(event.data2);
        switch (event.status & 0xf0)
        {
        case 0x90:
            if (velocity)
            {
                synth.playNote(channel, key, velocity, 0, event.noteId);
                break;
            }
            [[fallthrough]];
        case 0x80:
            synth.releaseNote(channel, key, velocity, event.noteId);
            break;
        case 0xa0:
            synth.polyAftertouch(channel, key, velocity);
            break;
        case 0xb0:
            synth.channelController(channel, key, velocity);
            break;
        case 0xd0:
            synth.channelAftertouch(channel, key);
            break;
        case 0xe0:
            synth.pitchBend(channel, (event.data2 << 7) + event.data1 - 8192);
            break;
        }
    }

    void render(const TimedEvent *events, int count, void *pcm, int frames)
    {
        int next = 0;
        for (int frame = 0; frame < frames; ++frame, ++cursor)
        {
            const int offset = cursor % BLOCK_SIZE;
            if (offset == 0)
            {
                synth.resetStateFromTimeData();
                for (int i = 0; i < pending; ++i)
                    dispatch(deferred[i]);
                pending = 0;
                while (next < count && events[next].frame <= frame)
                    dispatch(events[next++]);
                synth.process();
                if (synth.time_data.isPlaying)
                    synth.time_data.ppqPos +=
                        BLOCK_SIZE * synth.time_data.tempo / (60.0 * synth.storage.samplerate);
                for (int i = 0; i < BLOCK_SIZE; ++i)
                {
                    block[i][0] = synth.output[0][i];
                    block[i][1] = synth.output[1][i];
                }
            }
            std::memcpy(history[cursor % historyFrames], block[offset], sizeof(block[0]));
            std::memcpy(static_cast<char *>(pcm) + frame * sizeof(block[0]), block[offset],
                        sizeof(block[0]));
        }
        while (next < count)
            deferred[pending++] = events[next++];
    }
};

// Thread ownership keeps render lookup lock-free and prevents stale pointer reuse.
std::atomic<jlong> nextHandle{1};
using EngineMap = std::unordered_map<jlong, std::unique_ptr<Engine>>;
thread_local EngineMap engines;
std::mutex handoffMutex;
EngineMap detached;

void transfer(jlong handle, EngineMap &from, EngineMap &to)
{
    std::lock_guard lock(handoffMutex);
    auto current = from.find(handle);
    if (current == from.end())
        throw std::logic_error("Surge handle unavailable for transfer");
    auto [destination, inserted] = to.try_emplace(handle);
    if (!inserted)
        throw std::logic_error("Duplicate Surge handle");
    destination->second = std::move(current->second);
    from.erase(current);
}

Engine &engine(jlong handle)
{
    auto it = engines.find(handle);
    if (it == engines.end())
        throw std::logic_error("Closed Surge handle or wrong synthesis thread");
    return *it->second;
}

void raise(JNIEnv *env, const char *type, const char *message)
{
    if (env->ExceptionCheck())
        return;
    if (auto exception = env->FindClass(type))
        env->ThrowNew(exception, message);
}

template <typename Action> auto invoke(JNIEnv *env, Action action) noexcept -> decltype(action())
{
    try
    {
        return action();
    }
    catch (const std::invalid_argument &e)
    {
        raise(env, "java/lang/IllegalArgumentException", e.what());
    }
    catch (const std::bad_alloc &)
    {
        raise(env, "java/lang/OutOfMemoryError", "Surge allocation failed");
    }
    catch (const std::exception &e)
    {
        raise(env, "java/lang/IllegalStateException", e.what());
    }
    catch (...)
    {
        raise(env, "java/lang/IllegalStateException", "Unexpected Surge error");
    }
    return decltype(action())();
}
void require(bool condition, const char *message)
{
    if (!condition)
        throw std::invalid_argument(message);
}

void checkIndex(int index, size_t size)
{
    require(index >= 0 && static_cast<size_t>(index) < size, "Surge index out of range");
}

std::string readText(JNIEnv *env, jstring value)
{
    require(value != nullptr, "Missing text");
    const auto length = env->GetStringLength(value);
    require(length <= 1024 * 1024, "Text too long");
    if (!length)
        return {};
    return readPath(env, value).u8string();
}

jstring javaText(JNIEnv *env, const std::string &text)
{
    const auto chars = std::filesystem::u8path(text).u16string();
    std::vector<jchar> utf16(chars.begin(), chars.end());
    return env->NewString(utf16.data(), static_cast<jsize>(utf16.size()));
}

jfloatArray floats(JNIEnv *env, const float *data, int size)
{
    auto result = env->NewFloatArray(size);
    if (result && size)
        env->SetFloatArrayRegion(result, 0, size, data);
    return result;
}

modsources sourceId(int source)
{
    require(source > ms_original && source < n_modsources, "Invalid modulation source");
    return static_cast<modsources>(source);
}

modsources checkRoute(Engine &instance, int index, int source, int scene, int output)
{
    auto &parameter = instance.slot(index);
    checkIndex(scene, n_scenes);
    auto id = sourceId(source);
    checkIndex(output, instance.synth.getMaxModulationIndex(scene, id));
    require(!parameter.scene || parameter.scene == scene + 1, "Wrong modulation scene");
    return id;
}

int whole(float value, int lo, int hi)
{
    require(value >= lo && value <= hi && std::trunc(value) == value, "Invalid MSEG index");
    return static_cast<int>(value);
}

void applyMseg(MSEGStorage &m, const std::vector<float> &values)
{
    const int count = static_cast<int>(values.size() / 5) - 1;
    auto updated = m;
    updated.n_activeSegments = count;
    updated.loopMode = static_cast<MSEGStorage::LoopMode>(whole(values[0], 1, 3));
    updated.loop_start = whole(values[1], MSEGStorage::kLoopPointUnset, count);
    updated.loop_end = whole(values[2], MSEGStorage::kLoopPointUnset, count - 1);
    require((updated.loop_start >= 0 || updated.loop_start == MSEGStorage::kLoopPointUnset) &&
                (updated.loop_end >= -1 || updated.loop_end == MSEGStorage::kLoopPointUnset),
            "Invalid MSEG loop");
    updated.endpointMode = static_cast<MSEGStorage::EndpointMode>(whole(values[3], 1, 2));
    require(std::abs(values[4]) <= 1, "Invalid MSEG endpoint");
    float totalDuration = 0;
    for (int i = 0; i < count; ++i)
    {
        const auto *v = values.data() + 5 * (i + 1);
        const auto type = whole(v[2], 1, MSEGStorage::segment::RATCHET_8);
        require(type != MSEGStorage::segment::NONE && v[0] >= 0 && v[0] <= 3600 &&
                    std::abs(v[1]) <= 1 && v[3] >= 0 && v[3] <= 1 && std::abs(v[4]) <= 1,
                "Invalid MSEG segment");
        auto &seg = updated.segments[i];
        seg.type = static_cast<MSEGStorage::segment::Type>(type);
        seg.duration = v[0];
        totalDuration += v[0];
        seg.v0 = v[1];
        seg.cpduration = v[3];
        seg.cpv = v[4];
    }
    require(totalDuration > 0, "Empty MSEG duration");
    updated.segments[count - 1].nv1 = values[4];
    Surge::MSEG::rebuildCache(&updated);
    m = updated;
}

void updateParameter(Engine &instance, int index, float value)
{
    auto &p = instance.slot(index);
    auto &synth = instance.synth;
    synth.setParameter01(synth.idForParameter(&p), value);
    if (p.ctrltype == ct_osctype || p.ctrltype == ct_fxtype)
        synth.processAudioThreadOpsWhenAudioEngineUnavailable();
}

int parameterOptions(const Parameter &p)
{
    return (p.can_extend_range() ? 1 : 0) | (p.can_be_absolute() ? 2 : 0) |
           (p.can_temposync() ? 4 : 0) | (p.can_deactivate() ? 8 : 0);
}

std::string wavetableName(SurgeStorage &storage, const std::filesystem::path &path)
{
    auto relative = path.lexically_relative(storage.datapath);
    auto first = relative.begin();
    if (first != relative.end() && *first == "wavetables")
        return relative.lexically_relative("wavetables").generic_u8string();
    if (first != relative.end() && *first == "wavetables_3rdparty")
        return "@thirdparty/" +
               relative.lexically_relative("wavetables_3rdparty").generic_u8string();
    return "@user/" + path.lexically_relative(storage.userWavetablesPath).generic_u8string();
}

jobject describeParameter(JNIEnv *env, jclass cls, jmethodID ctor, Parameter &p, int index)
{
    const auto unit = p.absolute && p.displayInfo.absoluteUnit[0] ? p.displayInfo.absoluteUnit
                                                                  : p.displayInfo.unit;
    return env->NewObject(cls, ctor, index, javaText(env, p.get_storage_name()),
                          javaText(env, p.ui_identifier), p.scene, p.ctrlgroup, p.ctrlgroup_entry,
                          p.valtype, p.ctrltype, p.normalized_to_value(0), p.normalized_to_value(1),
                          p.get_default_value_f01(), javaText(env, unit), p.modulateable,
                          p.appears_deactivated(), p.extend_range);
}

jmethodID parameterConstructor(JNIEnv *env, jclass cls)
{
    return env->GetMethodID(
        cls, "<init>", "(ILjava/lang/String;Ljava/lang/String;IIIIIFFFLjava/lang/String;ZZZ)V");
}

template <typename Make> jobjectArray objectArray(JNIEnv *env, jclass cls, size_t count, Make make)
{
    const auto size = static_cast<jsize>(count);
    auto result = env->NewObjectArray(size, cls, nullptr);
    if (!result)
        return nullptr;
    for (jsize i = 0; i < size; ++i)
    {
        if (env->PushLocalFrame(8) < 0)
            return nullptr;
        auto item = make(i);
        if (item)
            env->SetObjectArrayElement(result, i, item);
        env->PopLocalFrame(nullptr);
        if (env->ExceptionCheck())
            return nullptr;
    }
    return result;
}

void generateWave(SurgeSynthesizer &synth, OscillatorStorage &oscillator, std::string script,
                  int resolutionBase, int frames)
{
    namespace scripts = Surge::WavetableScript;
    require(resolutionBase >= 1 && resolutionBase <= 8 && frames >= 1 && frames <= max_subtables,
            "Invalid wavetable dimensions");
    std::string error;
    scripts::LuaWTEvaluator evaluator;
    evaluator.setStorage(&synth.storage);
    evaluator.setErrorOut(&error);
    evaluator.setScript(script);
    evaluator.setResolution(scripts::resolutionForResBase(resolutionBase));
    evaluator.setFrameCount(frames);
    evaluator.setSnapshotBundle(scripts::SnapshotBundle::current(&synth.storage, oscillator));
    auto built = evaluator.populateWavetable();
    if (!error.empty() || !built.ok || !built.samples ||
        !std::all_of(built.samples.get(),
                     built.samples.get() + built.header.n_samples * built.header.n_tables,
                     [](float sample) { return std::isfinite(sample); }) ||
        !oscillator.wt.BuildWT(built.samples.get(), built.header, false))
        throw std::invalid_argument(error.empty() ? "Invalid wavetable script" : error);
    oscillator.wt.current_id = -1;
    oscillator.wavetable_display_name = "Script";
    oscillator.wavetable_script = std::move(script);
    oscillator.wavetable_script_res_base = resolutionBase;
    oscillator.wavetable_script_nframes = frames;
}

void activateWavetable(Engine &instance, OscillatorStorage &oscillator)
{
    if (!uses_wavetabledata(oscillator.type.val.i))
    {
        oscillator.queue_type = ot_wavetable;
        instance.synth.processAudioThreadOpsWhenAudioEngineUnavailable();
    }
    instance.synth.storage.getPatch().isDirty = true;
}

// Measure a fresh filter with a log sweep, following Surge's JUCE FilterPlotter.
void measureFilter(std::vector<float> &response, sst::filters::FilterType type,
                   sst::filters::FilterSubType subtype, float pitch, float resonance, float gain)
{
    using namespace sst::filters;
    auto process = GetQFPtrFilterUnit(type, subtype);
    if (!process)
        return;
    constexpr int size = 32768;
    constexpr float rate = 96000.f;
    constexpr int delayLength = utilities::MAX_FB_COMB + utilities::SincTable::FIRipol_N;
    std::vector<float> delay(4 * delayLength);
    QuadFilterUnitState state{};
    for (int i = 0; i < 4; i++)
        state.DB[i] = delay.data() + i * delayLength;
    state.active[0] = 0xffffffff;
    FilterCoefficientMaker<> coefficients;
    coefficients.setSampleRateAndBlockSize(rate, 512);
    coefficients.MakeCoeffs(pitch, resonance, type, subtype, nullptr, false);
    coefficients.updateState(state);
    struct alignas(16) Buffers
    {
        float input[size], output[size], work[size];
    };
    auto buffers = std::make_unique<Buffers>();
    const float amplitude = std::exp2(gain / 18.f) / std::sqrt(2.f);
    const float period = size / std::log(1000.f);
    for (int i = 0; i < size; i++)
    {
        const float phase =
            2 * std::numbers::pi_v<float> * 20 * period * std::expm1(i / period) / rate;
        const float sample = amplitude * std::sin(phase);
        buffers->input[i] = sample;
        auto out = process(&state, SIMD_MM(set1_ps)(sample));
        buffers->output[i] = SIMD_MM(cvtss_f32)(out);
    }
    std::unique_ptr<PFFFT_Setup, decltype(&pffft_destroy_setup)> fft(
        pffft_new_setup(size, PFFFT_REAL), pffft_destroy_setup);
    if (!fft)
        throw std::bad_alloc();
    for (auto *data : {buffers->input, buffers->output})
        pffft_transform_ordered(fft.get(), data, data, buffers->work, PFFFT_FORWARD);
    auto gainDb = [&](int bin) {
        const int k = 2 * bin;
        auto magnitude = [k](const float *data) { return std::hypot(data[k], data[k + 1]); };
        const float ratio =
            magnitude(buffers->output) / std::max(1.e-9f, magnitude(buffers->input));
        return 20.f * std::log10(std::max(1.e-6f, ratio));
    };
    // Match FilterPlotter's 1/12-octave smoothing before log-axis resampling.
    // Only bins around 20 Hz ... 20 kHz are displayed. PFFFT packs DC and Nyquist together.
    const float halfBand = std::exp2(1.f / 24.f);
    const int lastBin = static_cast<int>(20000.f * size / rate) + 1;
    std::vector<double> sum(static_cast<int>(lastBin * halfBand) + 2);
    for (size_t bin = 1; bin + 1 < sum.size(); ++bin)
        sum[bin + 1] = sum[bin] + gainDb(static_cast<int>(bin));
    auto smoothed = [&](int bin) {
        const int low = static_cast<int>(bin / halfBand);
        const int high = static_cast<int>(bin * halfBand) + 1;
        return static_cast<float>((sum[high] - sum[low]) / (high - low));
    };
    for (size_t i = 0; i < response.size(); i++)
    {
        const float frequency =
            20.f * std::pow(1000.f, static_cast<float>(i) / (response.size() - 1));
        const float position = frequency * size / rate;
        const int bin = static_cast<int>(position);
        response[i] = std::lerp(smoothed(bin), smoothed(bin + 1), position - bin);
    }
}

} // namespace

extern "C"
{
    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_captureOscillator(
        JNIEnv *env, jclass, jlong handle, jint scene, jint osc)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            checkIndex(scene, n_scenes);
            checkIndex(osc, n_oscs);
            synth.storage.clipboard_copy(cp_oscmod, scene, osc);
            instance.copiedOscillator = true;
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_pasteOscillator(
        JNIEnv *env, jclass, jlong handle, jint scene, jint osc)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            checkIndex(scene, n_scenes);
            checkIndex(osc, n_oscs);
            require(instance.copiedOscillator, "Oscillator clipboard empty");
            synth.clear_osc_modulation(scene, osc);
            synth.storage.clipboard_paste(cp_osc, scene, osc);
            synth.storage.markPatchEdited();
            synth.processAudioThreadOpsWhenAudioEngineUnavailable();
        });
    }

    JNIEXPORT jboolean JNICALL
    Java_com_dfdyz_dpiano_client_audio_SurgeSynth_hasOscillatorClipboard(JNIEnv *env, jclass, jlong handle)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            return static_cast<jboolean>(instance.copiedOscillator);
        });
    }

    JNIEXPORT jobjectArray JNICALL
    Java_com_dfdyz_dpiano_client_audio_SurgeSynth_modulatorPresets(JNIEnv *env, jclass, jlong handle)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            const auto &files = instance.modulatorPresets();
            auto cls = env->FindClass("java/lang/String");
            if (!cls)
                return jobjectArray{};
            const auto root = synth.storage.datapath / "modulator_presets";
            return objectArray(env, cls, files.size(), [&](int i) {
                return javaText(env, files[i].lexically_relative(root).generic_u8string());
            });
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_loadModulatorPreset(
        JNIEnv *env, jclass, jlong handle, jint scene, jint lfo, jint index)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(lfo, n_lfos);
            const auto &files = instance.modulatorPresets();
            checkIndex(index, files.size());
            require(fs::is_regular_file(files[index]), "Missing modulator preset");
            patch.dawExtraState.editor.clearFormulaStateInScene(scene, lfo);
            synth.storage.modulatorPreset->loadPresetFrom(files[index], &synth.storage, scene, lfo);
            if (patch.scene[scene].lfo[lfo].shape.val.i == lt_formula)
                Surge::Formula::requestSharedDataWipe(&synth.storage);
            patch.isDirty = true;
        });
    }

    JNIEXPORT jobjectArray JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_fxPresets(JNIEnv *env,
                                                                                    jclass,
                                                                                    jlong handle,
                                                                                    jint slot)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(slot, n_fx_slots);
            auto &library = *synth.storage.fxUserPreset;
            auto presets = library.getPresetsForSingleType(patch.fx[slot].type.val.i);
            auto cls = env->FindClass("java/lang/String");
            if (!cls)
                return jobjectArray{};
            return objectArray(env, cls, presets.size(),
                               [&](int i) { return javaText(env, presets[i].name); });
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_loadFxPreset(JNIEnv *env, jclass,
                                                                               jlong handle,
                                                                               jint slot,
                                                                               jint index)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(slot, n_fx_slots);
            auto &library = *synth.storage.fxUserPreset;
            auto presets = library.getPresetsForSingleType(patch.fx[slot].type.val.i);
            checkIndex(index, presets.size());
            library.loadPresetOnto(presets[index], &synth.storage, &synth.fxsync[slot]);
            synth.fx_reload[slot] = true;
            synth.load_fx_needed = true;
            synth.processAudioThreadOpsWhenAudioEngineUnavailable();
            patch.isDirty = true;
        });
    }

    JNIEXPORT jobjectArray JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_impulseResponses(
        JNIEnv *env, jclass, jlong handle, jint slot)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(slot, n_fx_slots);
            auto &list = synth.storage.ir_list;
            auto cls = env->FindClass("java/lang/String");
            if (!cls)
                return jobjectArray{};
            const auto count = patch.fx[slot].type.val.i == fxt_convolution ? list.size() : 0;
            return objectArray(env, cls, count, [&](int i) {
                return javaText(
                    env, list[i]
                             .path.lexically_relative(synth.storage.datapath / "impulses_factory")
                             .generic_u8string());
            });
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_loadImpulseResponse(
        JNIEnv *env, jclass, jlong handle, jint slot, jint index)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(slot, n_fx_slots);
            require(patch.fx[slot].type.val.i == fxt_convolution, "Expected convolution effect");
            auto &list = synth.storage.ir_list;
            checkIndex(index, list.size());
            const auto &path = list[index].path;
            auto [rate, channels] = decodeFactoryImpulse(path);
            require(!channels.empty(), "Cannot decode impulse response");
            decltype(FxStorage::user_data) data;
            auto filename = std::string(pt_sys_data) + "/" +
                            path.lexically_relative(synth.storage.datapath).generic_u8string();
            data.emplace("filename", ArbitraryBlockStorage::from_string(filename));
            data.emplace("irname", ArbitraryBlockStorage::from_string(path.stem().u8string()));
            data.emplace("samplerate", ArbitraryBlockStorage::from_float(static_cast<float>(rate)));
            data.emplace("left", ArbitraryBlockStorage::from_floats(channels[0]));
            if (channels.size() == 2)
                data.emplace("right", ArbitraryBlockStorage::from_floats(channels[1]));
            synth.fxsync[slot].user_data = std::move(data);
            synth.fx_reload_user_data[slot] = true;
            synth.load_fx_needed = true;
            synth.processAudioThreadOpsWhenAudioEngineUnavailable();
        });
    }

    JNIEXPORT jfloatArray JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_oscillatorPreview(
        JNIEnv *env, jclass, jlong handle, jint scene, jint osc, jint frames)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(osc, n_oscs);
            auto &oscillator = patch.scene[scene].osc[osc];
            require(frames >= 2 && frames <= 4096, "Invalid oscillator preview length");
            pdata local[n_scene_params]{}, unmodulated[n_scene_params]{};
            patch.copy_scenedata(local, unmodulated, scene);
            local[oscillator.pitch.param_id_in_scene].f = 0;
            unmodulated[oscillator.pitch.param_id_in_scene].f = 0;
            alignas(16) unsigned char buffer[oscillator_buffer_size];
            auto destroy = [](Oscillator *voice) { voice->~Oscillator(); };
            std::unique_ptr<Oscillator, decltype(destroy)> voice(
                spawn_osc(oscillator.type.val.i, &synth.storage, &oscillator, local, unmodulated,
                          buffer),
                destroy);
            std::vector<float> samples(frames);
            if (voice && voice->allow_display())
            {
                const float pitch =
                    69.f + 12.f * std::log2(2.f * synth.storage.samplerate / (440.f * frames));
                voice->init(pitch, true, true);
                sst::filters::HalfRate::HalfRateFilter decimator(6, true);
                decimator.reset();
                alignas(16) float right[BLOCK_SIZE_OS];
                for (int offset = 0; offset < frames; offset += BLOCK_SIZE)
                {
                    voice->process_block(pitch);
                    std::copy_n(voice->output, BLOCK_SIZE_OS, right);
                    decimator.process_block_D2(voice->output, right, BLOCK_SIZE_OS);
                    std::copy_n(voice->output, std::min<int>(BLOCK_SIZE, frames - offset),
                                samples.begin() + offset);
                }
            }
            return floats(env, samples.data(), frames);
        });
    }

    JNIEXPORT jfloatArray JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_envelopePreview(
        JNIEnv *env, jclass, jlong handle, jint scene, jint envelope, jint frames)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(envelope, 2);
            require(frames >= 2 && frames <= 4096, "Invalid envelope preview length");
            pdata local[n_scene_params]{}, unmodulated[n_scene_params]{};
            patch.copy_scenedata(local, unmodulated, scene);
            auto &settings = patch.scene[scene].adsr[envelope];
            ADSRModulationSource preview;
            preview.init(&synth.storage, &settings, local, nullptr);
            preview.attack();
            auto seconds = [&](const Parameter &p) {
                return std::exp2(p.val.f) * (p.temposync ? synth.storage.temposyncratio_inv : 1.f);
            };
            const auto gate = seconds(settings.a) + seconds(settings.d) + .15f;
            const auto duration = gate + seconds(settings.r);
            const float blocksPerSecond = synth.storage.samplerate / BLOCK_SIZE;
            const int releaseBlock = static_cast<int>(gate * blocksPerSecond);
            int block = 0;
            float previous = preview.get_output(0);
            std::vector<float> samples(frames);
            samples.front() = previous;
            for (int i = 1; i < frames; i++)
            {
                const float position = i * duration * blocksPerSecond / (frames - 1);
                while (block <= position)
                {
                    previous = preview.get_output(0);
                    if (block == releaseBlock)
                        preview.release();
                    preview.process_block();
                    ++block;
                }
                samples[i] = std::lerp(previous, preview.get_output(0), position - (block - 1));
            }
            return floats(env, samples.data(), frames);
        });
    }

    JNIEXPORT jfloatArray JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_filterResponse(
        JNIEnv *env, jclass, jlong handle, jint scene, jint filter, jint bins)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(filter, 2);
            require(bins >= 2 && bins <= 4096, "Invalid filter response length");
            auto &settings = patch.scene[scene];
            auto &unit = settings.filterunit[filter];
            float cutoff = unit.cutoff.val.f;
            float resonance = unit.resonance.val.f;
            if (filter == 1 && settings.f2_cutoff_is_offset.val.b)
                cutoff += settings.filterunit[0].cutoff.val.f;
            if (filter == 1 && settings.f2_link_resonance.val.b)
                resonance = settings.filterunit[0].resonance.val.f;
            std::vector<float> response(bins);
            measureFilter(response, static_cast<sst::filters::FilterType>(unit.type.val.i),
                          static_cast<sst::filters::FilterSubType>(unit.subtype.val.i), cutoff,
                          resonance, settings.level_pfg.val.f);
            return floats(env, response.data(), bins);
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_setPolyphony(JNIEnv *env, jclass,
                                                                               jlong handle,
                                                                               jint voices)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            auto &limit = patch.polylimit;
            require(voices >= limit.val_min.i && voices <= limit.val_max.i,
                    "Polyphony must be 2 to 64");
            synth.setParameter01(
                synth.idForParameter(&limit),
                Parameter::intScaledToFloat(voices, limit.val_max.i, limit.val_min.i));
        });
    }

    JNIEXPORT jint JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_polyphony(JNIEnv *env, jclass,
                                                                            jlong handle)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            return patch.polylimit.val.i;
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_setTransport(JNIEnv *env, jclass,
                                                                               jlong handle,
                                                                               jdouble ppq,
                                                                               jboolean playing)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            require(std::isfinite(ppq), "Invalid transport position");
            synth.time_data.ppqPos = ppq;
            synth.time_data.isPlaying = playing;
            synth.transportRunning = playing;
            synth.resetStateFromTimeData();
        });
    }

    JNIEXPORT jboolean JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_noteActive(JNIEnv *env,
                                                                                 jclass,
                                                                                 jlong handle,
                                                                                 jint noteId)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            require(noteId >= 0, "Invalid note id");
            for (const auto &scene : synth.voices)
                for (const auto *voice : scene)
                    if (voice->host_note_id == noteId && voice->state.gate)
                        return true;
            return false;
        });
    }

    JNIEXPORT jfloatArray JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_spectrum(JNIEnv *env,
                                                                                  jclass,
                                                                                  jlong handle,
                                                                                  jint frames)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            require(frames >= 64 && frames <= Engine::historyFrames && !(frames & (frames - 1)),
                    "FFT length must be a power of 2 between 64 and 4096");
            if (instance.fftFrames != frames)
            {
                instance.fft.reset(pffft_new_setup(frames, PFFFT_REAL));
                instance.fftFrames = instance.fft ? frames : 0;
                if (!instance.fft)
                    throw std::bad_alloc();
            }
            alignas(64) float input[Engine::historyFrames], output[Engine::historyFrames],
                work[Engine::historyFrames];
            for (int i = 0; i < frames; ++i)
            {
                auto &sample =
                    instance.history[(instance.cursor - frames + i) % Engine::historyFrames];
                const auto window =
                    .5f - .5f * std::cos(2.f * std::numbers::pi_v<float> * i / frames);
                input[i] = (sample[0] + sample[1]) * .5f * window;
            }
            pffft_transform_ordered(instance.fft.get(), input, output, work, PFFFT_FORWARD);
            input[0] = 2.f * std::abs(output[0]) / frames;
            for (int i = 1; i < frames / 2; ++i)
                input[i] = 4.f * std::hypot(output[2 * i], output[2 * i + 1]) / frames;
            return floats(env, input, frames / 2);
        });
    }

    JNIEXPORT jfloatArray JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_levels(JNIEnv *env, jclass,
                                                                                jlong handle)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            float peaks[2]{};
            for (int i = 1; i <= 192; ++i)
            {
                auto &sample = instance.history[(instance.cursor - i) % Engine::historyFrames];
                for (int channel = 0; channel < 2; ++channel)
                    peaks[channel] = std::max(peaks[channel], std::abs(sample[channel]));
            }
            return floats(env, peaks, 2);
        });
    }

    JNIEXPORT jfloatArray JNICALL
    Java_com_dfdyz_dpiano_client_audio_SurgeSynth_parameterValues(JNIEnv *env, jclass, jlong handle)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            std::vector<float> values;
            values.reserve(patch.param_ptr.size());
            for (auto p : patch.param_ptr)
                values.push_back(p->get_value_f01());
            return floats(env, values.data(), static_cast<int>(values.size()));
        });
    }

    JNIEXPORT jobjectArray JNICALL
    Java_com_dfdyz_dpiano_client_audio_SurgeSynth_parameterDisplays(JNIEnv *env, jclass, jlong handle)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            auto cls = env->FindClass("java/lang/String");
            if (!cls)
                return jobjectArray{};
            return objectArray(env, cls, patch.param_ptr.size(), [&](int i) {
                return javaText(env, patch.param_ptr[i]->get_display());
            });
        });
    }

    JNIEXPORT jobjectArray JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_parameters(JNIEnv *env,
                                                                                     jclass,
                                                                                     jlong handle)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            auto cls = env->FindClass("com/dfdyz/dpiano/client/audio/SurgeParameter");
            if (!cls)
                return jobjectArray{};
            auto ctor = parameterConstructor(env, cls);
            if (!ctor)
                return jobjectArray{};
            return objectArray(env, cls, patch.param_ptr.size(), [&](int i) {
                return describeParameter(env, cls, ctor, *patch.param_ptr[i], i);
            });
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_setParameters(JNIEnv *env, jclass,
                                                                                jlong handle,
                                                                                jintArray indices,
                                                                                jfloatArray values)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto count = indices ? env->GetArrayLength(indices) : -1;
            require(values && count >= 0 && count <= n_total_params &&
                        env->GetArrayLength(values) == count,
                    "Expected matching parameter arrays");
            if (!count)
                return;
            std::array<jint, n_total_params> slots;
            std::array<jfloat, n_total_params> normalized;
            env->GetIntArrayRegion(indices, 0, count, slots.data());
            env->GetFloatArrayRegion(values, 0, count, normalized.data());
            for (int i = 0; i < count; ++i)
            {
                instance.slot(slots[i]);
                require(normalized[i] >= 0 && normalized[i] <= 1, "Invalid normalized parameter");
            }
            for (int i = 0; i < count; ++i)
                updateParameter(instance, slots[i], normalized[i]);
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_captureWavetable(
        JNIEnv *env, jclass, jlong handle, jint scene, jint osc, jint slot)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(osc, n_oscs);
            auto &oscillator = patch.scene[scene].osc[osc];
            checkIndex(slot, n_wt_snapshots);
            require(oscillator.wt.everBuilt, "No wavetable loaded");
            auto snapshot = std::make_unique<Wavetable>();
            snapshot->Copy(&oscillator.wt);
            std::lock_guard lock(synth.storage.wtSnapshotMutex);
            oscillator.wtSnapshots[slot] = std::move(snapshot);
            ++oscillator.wtSnapshotsVersion;
            patch.isDirty = true;
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_restoreWavetable(
        JNIEnv *env, jclass, jlong handle, jint scene, jint osc, jint slot)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(osc, n_oscs);
            auto &oscillator = patch.scene[scene].osc[osc];
            checkIndex(slot, n_wt_snapshots);
            {
                std::lock_guard lock(synth.storage.wtSnapshotMutex);
                auto &snapshot = oscillator.wtSnapshots[slot];
                require(snapshot != nullptr, "Empty wavetable snapshot");
                oscillator.wt.Copy(snapshot.get());
            }
            oscillator.wavetable_display_name = "Snapshot " + std::to_string(slot + 1);
            activateWavetable(instance, oscillator);
        });
    }

    JNIEXPORT jboolean JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_hasWavetableSnapshot(
        JNIEnv *env, jclass, jlong handle, jint scene, jint osc, jint slot)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(osc, n_oscs);
            auto &oscillator = patch.scene[scene].osc[osc];
            checkIndex(slot, n_wt_snapshots);
            std::lock_guard lock(synth.storage.wtSnapshotMutex);
            return oscillator.wtSnapshots[slot] != nullptr;
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_setParameterFlags(
        JNIEnv *env, jclass, jlong handle, jint index, jint flags)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            auto &p = instance.slot(index);
            const int supported = parameterOptions(p);
            require((flags & ~supported) == 0, "Unsupported parameter option");
            if (supported & 1)
                p.set_extend_range(flags & 1);
            if (supported & 2)
                p.absolute = flags & 2;
            if (supported & 4)
                p.temposync = flags & 4;
            if (supported & 8)
                p.deactivated = flags & 8;
            patch.isDirty = true;
        });
    }

    JNIEXPORT jint JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_parameterFlags(JNIEnv *env,
                                                                                 jclass,
                                                                                 jlong handle,
                                                                                 jint index)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &p = instance.slot(index);
            return parameterOptions(p) & ((p.extend_range ? 1 : 0) | (p.absolute ? 2 : 0) |
                                          (p.temposync ? 4 : 0) | (p.deactivated ? 8 : 0));
        });
    }

    JNIEXPORT jint JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_supportedParameterFlags(
        JNIEnv *env, jclass, jlong handle, jint index)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            return parameterOptions(instance.slot(index));
        });
    }

    JNIEXPORT jstring JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_parameterDisplayAt(
        JNIEnv *env, jclass, jlong handle, jint index, jfloat normalized)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            require(normalized >= 0 && normalized <= 1, "Invalid normalized value");
            return javaText(env, instance.slot(index).get_display(true, normalized));
        });
    }

    JNIEXPORT jobjectArray JNICALL
    Java_com_dfdyz_dpiano_client_audio_SurgeSynth_modulationSources(JNIEnv *env, jclass, jlong handle)
    {
        return invoke(env, [&] {
            engine(handle);
            auto cls = env->FindClass("java/lang/String");
            if (!cls)
                return jobjectArray{};
            return objectArray(env, cls, n_modsources,
                               [&](int i) { return javaText(env, modsource_names[i]); });
        });
    }

    JNIEXPORT jint JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_modulationOutputs(
        JNIEnv *env, jclass, jlong handle, jint source, jint scene)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            checkIndex(scene, n_scenes);
            return synth.getMaxModulationIndex(scene, sourceId(source));
        });
    }

    JNIEXPORT jboolean JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_modulationBipolar(
        JNIEnv *env, jclass, jlong handle, jint source)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            return synth.isBipolarModulation(sourceId(source));
        });
    }

    JNIEXPORT jfloatArray JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_lfoPreview(
        JNIEnv *env, jclass, jlong handle, jint scene, jint lfo, jint frames)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(lfo, n_lfos);
            require(frames >= 1 && frames <= 4096, "Invalid LFO preview length");
            pdata local[n_scene_params]{}, unmodulated[n_scene_params]{};
            patch.copy_scenedata(local, unmodulated, scene);
            auto &settings = patch.scene[scene].lfo[lfo];
            local[settings.trigmode.param_id_in_scene].i = lm_keytrigger;
            LFOModulationSource preview;
            preview.assign(&synth.storage, &settings, local, nullptr,
                           &patch.stepsequences[scene][lfo], &patch.msegs[scene][lfo],
                           &patch.formulamods[scene][lfo], true);
            preview.setIsVoice(lfo < n_lfos_voice);
            Surge::Formula::setupEvaluatorStateFrom(preview.formulastate, patch, scene);
            preview.attack();
            std::vector<float> samples(frames);
            for (auto &value : samples)
            {
                preview.process_block();
                value = preview.get_output(0);
            }
            preview.completedModulation();
            return floats(env, samples.data(), frames);
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_importWavetable(
        JNIEnv *env, jclass, jlong handle, jint scene, jint osc, jstring path)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(osc, n_oscs);
            auto &oscillator = patch.scene[scene].osc[osc];
            const auto file = readPath(env, path);
            require(std::filesystem::is_regular_file(file), "Wavetable file missing");
            auto extension = file.extension().string();
            std::transform(extension.begin(), extension.end(), extension.begin(),
                           [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
            require(extension == ".wt" || extension == ".wav", "Expected a .wt or .wav file");
            auto candidate = std::make_unique<Wavetable>();
            std::string metadata;
            auto filename = file.u8string();
            const bool ok =
                extension == ".wt"
                    ? synth.storage.load_wt_wt(filename, candidate.get(), metadata)
                    : synth.storage.load_wt_wav_portable(filename, candidate.get(), metadata);
            require(ok && candidate->everBuilt, "Unable to load wavetable");
            oscillator.wt.Copy(candidate.get());
            oscillator.wavetable_display_name = file.stem().u8string();
            oscillator.wavetable_script.clear();
            if (!metadata.empty())
                synth.storage.parse_wt_metadata(metadata, &oscillator);
            activateWavetable(instance, oscillator);
        });
    }
    JNIEXPORT jobject JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_parameter(JNIEnv *env, jclass,
                                                                               jlong handle,
                                                                               jint index)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &p = instance.slot(index);
            auto cls = env->FindClass("com/dfdyz/dpiano/client/audio/SurgeParameter");
            if (!cls)
                return jobject{};
            auto ctor = parameterConstructor(env, cls);
            if (!ctor)
                return jobject{};
            return describeParameter(env, cls, ctor, p, index);
        });
    }

    JNIEXPORT jfloat JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_parseParameter(
        JNIEnv *env, jclass, jlong handle, jint index, jstring text)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &p = instance.slot(index);
            std::string error;
            pdata parsed{};
            require(p.ctrltype != ct_none, "Inactive parameter");
            if (!p.set_value_from_string_onto(readText(env, text), parsed, error))
                throw std::invalid_argument(error.empty() ? "Invalid parameter value" : error);
            if (p.valtype == vt_bool)
                return parsed.b ? 1.f : 0.f;
            if (p.valtype == vt_int)
                return Parameter::intScaledToFloat(parsed.i, p.val_max.i, p.val_min.i);
            const float value = p.value_to_normalized(parsed.f);
            require(value >= 0 && value <= 1, "Parameter out of bounds");
            return value;
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_setTempo(JNIEnv *env, jclass,
                                                                           jlong handle,
                                                                           jdouble bpm)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            require(bpm >= 20 && bpm <= 400, "Expected 20 to 400 BPM");
            synth.time_data.tempo = bpm;
            synth.resetStateFromTimeData();
        });
    }

    JNIEXPORT jfloatArray JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_visualization(JNIEnv *env,
                                                                                       jclass,
                                                                                       jlong handle,
                                                                                       jint frames)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            require(frames > 0 && frames <= Engine::historyFrames, "Expected 1 to 4096 frames");
            auto result = env->NewFloatArray(frames * 2);
            if (!result)
                return result;
            const int start = (instance.cursor - frames) % Engine::historyFrames;
            const int first = std::min<int>(frames, Engine::historyFrames - start);
            env->SetFloatArrayRegion(result, 0, 2 * first, instance.history[start]);
            if (first < frames)
                env->SetFloatArrayRegion(result, 2 * first, 2 * (frames - first),
                                         instance.history[0]);
            return result;
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_setMacro(JNIEnv *env, jclass,
                                                                           jlong handle, jint macro,
                                                                           jfloat value)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            checkIndex(macro, n_customcontrollers);
            require(value >= 0 && value <= 1, "Invalid macro value");
            synth.setMacroParameter01(macro, value);
        });
    }

    JNIEXPORT jfloat JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_getMacro(JNIEnv *env, jclass,
                                                                             jlong handle,
                                                                             jint macro)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(macro, n_customcontrollers);
            auto target = synth.getMacroParameterTarget01(macro);
            return patch.scene[0].modsources[ms_ctrl1 + macro]->is_bipolar() ? (target + 1.f) * .5f
                                                                             : target;
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_configureMacro(
        JNIEnv *env, jclass, jlong handle, jint macro, jstring label, jboolean bipolar)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(macro, n_customcontrollers);
            auto name = readText(env, label);
            auto &dest = patch.CustomControllerLabel[macro];
            require(name.size() < sizeof(dest), "Macro label too long");
            std::memcpy(dest, name.c_str(), name.size() + 1);
            for (auto &sc : patch.scene)
                sc.modsources[ms_ctrl1 + macro]->set_bipolar(bipolar);
            patch.isDirty = true;
        });
    }

    JNIEXPORT jstring JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_macroLabel(JNIEnv *env, jclass,
                                                                                jlong handle,
                                                                                jint macro)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(macro, n_customcontrollers);
            return javaText(env, patch.CustomControllerLabel[macro]);
        });
    }

    JNIEXPORT jboolean JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_macroBipolar(JNIEnv *env,
                                                                                   jclass,
                                                                                   jlong handle,
                                                                                   jint macro)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(macro, n_customcontrollers);
            return patch.scene[0].modsources[ms_ctrl1 + macro]->is_bipolar();
        });
    }

    JNIEXPORT jboolean JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_validModulation(
        JNIEnv *env, jclass, jlong handle, jint index, jint source)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            instance.slot(index);
            return synth.isValidModulation(index, sourceId(source));
        });
    }

    JNIEXPORT jintArray JNICALL
    Java_com_dfdyz_dpiano_client_audio_SurgeSynth_modulationRoutes(JNIEnv *env, jclass, jlong handle)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            std::vector<jint> values;
            for (int sc = 0; sc < n_scenes; ++sc)
                for (int src = 1; src < n_modsources; ++src)
                {
                    auto id = static_cast<modsources>(src);
                    for (auto [dest, out] : synth.getModulationsFromSource(sc, id))
                        values.insert(values.end(),
                                      {dest, src, sc, out,
                                       synth.isModulationMuted(dest, id, sc, out) ? 1 : 0});
                }
            auto result = env->NewIntArray(static_cast<jsize>(values.size()));
            if (result && !values.empty())
                env->SetIntArrayRegion(result, 0, static_cast<jsize>(values.size()), values.data());
            return result;
        });
    }

    JNIEXPORT jfloat JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_getModulation(
        JNIEnv *env, jclass, jlong handle, jint index, jint source, jint scene, jint output)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto id = checkRoute(instance, index, source, scene, output);
            return synth.getModDepth01(index, id, scene, output);
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_setModulation(
        JNIEnv *env, jclass, jlong handle, jint index, jint source, jint scene, jint output,
        jfloat depth)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto id = checkRoute(instance, index, source, scene, output);
            require(depth >= -1 && depth <= 1 &&
                        synth.setModDepth01(index, id, scene, output, depth),
                    "Invalid modulation");
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_muteModulation(
        JNIEnv *env, jclass, jlong handle, jint index, jint source, jint scene, jint output,
        jboolean muted)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto id = checkRoute(instance, index, source, scene, output);
            synth.muteModulation(index, id, scene, output, muted);
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_clearModulation(
        JNIEnv *env, jclass, jlong handle, jint index, jint source, jint scene, jint output)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto id = checkRoute(instance, index, source, scene, output);
            synth.clearModulation(index, id, scene, output, true);
        });
    }

    JNIEXPORT jint JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_lfoShape(JNIEnv *env, jclass,
                                                                           jlong handle, jint scene,
                                                                           jint lfo)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(lfo, n_lfos);
            return patch.scene[scene].lfo[lfo].shape.val.i;
        });
    }

    JNIEXPORT jfloatArray JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_steps(JNIEnv *env, jclass,
                                                                               jlong handle,
                                                                               jint scene, jint lfo)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(lfo, n_lfos);
            return floats(env, patch.stepsequences[scene][lfo].steps, n_stepseqsteps);
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_setStep(JNIEnv *env, jclass,
                                                                          jlong handle, jint scene,
                                                                          jint lfo, jint step,
                                                                          jfloat value)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(lfo, n_lfos);
            checkIndex(step, n_stepseqsteps);
            require(value >= -1 && value <= 1, "Invalid step value");
            patch.stepsequences[scene][lfo].steps[step] = value;
            patch.isDirty = true;
        });
    }

    JNIEXPORT jlongArray JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_stepOptions(
        JNIEnv *env, jclass, jlong handle, jint scene, jint lfo)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(lfo, n_lfos);
            auto &sequence = patch.stepsequences[scene][lfo];
            jlong values[] = {sequence.loop_start, sequence.loop_end,
                              static_cast<jlong>(sequence.trigmask)};
            auto result = env->NewLongArray(3);
            if (result)
                env->SetLongArrayRegion(result, 0, 3, values);
            return result;
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_setStepOptions(
        JNIEnv *env, jclass, jlong handle, jint scene, jint lfo, jint start, jint end, jlong mask)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(lfo, n_lfos);
            checkIndex(start, n_stepseqsteps);
            checkIndex(end, n_stepseqsteps);
            require(mask >= 0 && mask < (1LL << 48), "Invalid step trigger mask");
            auto &sequence = patch.stepsequences[scene][lfo];
            sequence.loop_start = start;
            sequence.loop_end = end;
            sequence.trigmask = mask;
            patch.isDirty = true;
        });
    }

    JNIEXPORT jfloatArray JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_mseg(JNIEnv *env, jclass,
                                                                              jlong handle,
                                                                              jint scene, jint lfo)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(lfo, n_lfos);
            const auto &m = patch.msegs[scene][lfo];
            const int count = m.n_activeSegments;
            std::vector<float> values{float(m.loopMode), float(m.loop_start), float(m.loop_end),
                                      float(m.endpointMode),
                                      count ? m.segments[count - 1].nv1 : 0.f};
            for (int i = 0; i < count; ++i)
            {
                auto &seg = m.segments[i];
                values.insert(values.end(),
                              {seg.duration, seg.v0, float(seg.type), seg.cpduration, seg.cpv});
            }
            return floats(env, values.data(), static_cast<int>(values.size()));
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_setMseg(JNIEnv *env, jclass,
                                                                          jlong handle, jint scene,
                                                                          jint lfo,
                                                                          jfloatArray data)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(lfo, n_lfos);
            auto size = data ? env->GetArrayLength(data) : 0;
            require(size >= 10 && size <= 5 * (1 + max_msegs) && size % 5 == 0,
                    "Invalid MSEG data");
            std::vector<float> values(size);
            env->GetFloatArrayRegion(data, 0, size, values.data());
            applyMseg(patch.msegs[scene][lfo], values);
            patch.isDirty = true;
        });
    }

    JNIEXPORT jfloatArray JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_msegPreview(
        JNIEnv *env, jclass, jlong handle, jint scene, jint lfo, jint frames)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(lfo, n_lfos);
            require(frames >= 2 && frames <= 4096, "Invalid preview length");
            auto m = patch.msegs[scene][lfo];
            Surge::MSEG::EvaluatorState state{42};
            std::vector<float> samples(frames);
            if (m.n_activeSegments)
                for (int i = 0; i < frames; ++i)
                {
                    float phase = m.totalDuration * i / (frames - 1);
                    int wholePhase = static_cast<int>(phase);
                    samples[i] =
                        Surge::MSEG::valueAt(wholePhase, phase - wholePhase, 0, &m, &state, true);
                }
            return floats(env, samples.data(), frames);
        });
    }

    JNIEXPORT jobjectArray JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_wavetables(JNIEnv *env,
                                                                                     jclass,
                                                                                     jlong handle)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &list = synth.storage.wt_list;
            auto cls = env->FindClass("java/lang/String");
            if (!cls)
                return jobjectArray{};
            auto result = env->NewObjectArray(static_cast<jsize>(list.size()), cls, nullptr);
            if (!result)
                return result;
            for (size_t i = 0; i < list.size(); ++i)
            {
                auto name = javaText(env, wavetableName(synth.storage, list[i].path));
                if (!name)
                    break;
                env->SetObjectArrayElement(result, static_cast<jsize>(i), name);
                env->DeleteLocalRef(name);
                if (env->ExceptionCheck())
                    break;
            }
            return result;
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_setWavetable(JNIEnv *env, jclass,
                                                                               jlong handle,
                                                                               jint scene, jint osc,
                                                                               jint id)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(osc, n_oscs);
            auto &oscillator = patch.scene[scene].osc[osc];
            checkIndex(id, synth.storage.wt_list.size());
            const auto &file = synth.storage.wt_list[id];
            if (file.path.extension() == ".wtscript")
            {
                auto candidate = std::make_unique<OscillatorStorage>();
                std::string error;
                if (!Surge::WavetableScript::LuaWTEvaluator::loadWtscriptMetadata(
                        file.path, &synth.storage, candidate.get(), &error))
                    throw std::invalid_argument(error.empty() ? "Invalid factory wavetable script"
                                                              : error);
                auto relative = file.path.lexically_relative(synth.storage.datapath / "wavetables");
                const auto cache =
                    synth.storage.datapath / "dpiano-waves" / relative.replace_extension(".wt");
                std::string metadata;
                require(synth.storage.load_wt_wt(cache.u8string(), &candidate->wt, metadata),
                        "Missing generated factory wave");
                oscillator.wt.Copy(&candidate->wt);
                oscillator.wavetable_script = std::move(candidate->wavetable_script);
                oscillator.wavetable_script_res_base = candidate->wavetable_script_res_base;
                oscillator.wavetable_script_nframes = candidate->wavetable_script_nframes;
                oscillator.wtSnapshots = std::move(candidate->wtSnapshots);
                ++oscillator.wtSnapshotsVersion;
                oscillator.wavetable_display_name = file.name;
                oscillator.wt.current_id = id;
            }
            else
            {
                synth.storage.load_wt(id, &oscillator.wt, &oscillator);
            }
            activateWavetable(instance, oscillator);
        });
    }

    JNIEXPORT jint JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_wavetableId(JNIEnv *env, jclass,
                                                                              jlong handle,
                                                                              jint scene, jint osc)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(osc, n_oscs);
            auto &oscillator = patch.scene[scene].osc[osc];
            return oscillator.wt.everBuilt ? oscillator.wt.current_id : -1;
        });
    }

    JNIEXPORT jint JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_wavetableFrames(
        JNIEnv *env, jclass, jlong handle, jint scene, jint osc)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(osc, n_oscs);
            auto &oscillator = patch.scene[scene].osc[osc];
            return oscillator.wt.everBuilt ? static_cast<int>(oscillator.wt.n_tables) : 0;
        });
    }

    JNIEXPORT jfloatArray JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_wavetableFrame(
        JNIEnv *env, jclass, jlong handle, jint scene, jint osc, jint frame)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(osc, n_oscs);
            auto &oscillator = patch.scene[scene].osc[osc];
            auto &wt = oscillator.wt;
            checkIndex(frame, wt.everBuilt ? wt.n_tables : 0);
            return floats(env, wt.TableF32WeakPointers[0][frame], wt.size);
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_reorderFx(JNIEnv *env, jclass,
                                                                            jlong handle,
                                                                            jint source,
                                                                            jint target, jint mode)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            checkIndex(source, n_fx_slots);
            checkIndex(target, n_fx_slots);
            require(mode >= 1 && mode <= 3 && source != target, "Invalid FX reorder operation");
            synth.reorderFx(source, target, static_cast<SurgeSynthesizer::FXReorderMode>(mode));
            synth.processAudioThreadOpsWhenAudioEngineUnavailable();
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_setTuning(JNIEnv *env, jclass,
                                                                            jlong handle,
                                                                            jstring scl,
                                                                            jstring kbm)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto scaleText = readText(env, scl);
            auto mappingText = readText(env, kbm);
            if (scaleText.empty() && mappingText.empty())
            {
                synth.storage.retuneTo12TETScaleC261Mapping();
                return;
            }
            try
            {
                auto scale = scaleText.empty() ? Tunings::evenTemperament12NoteScale()
                                               : Tunings::parseSCLData(scaleText);
                auto mapping = mappingText.empty() ? Tunings::KeyboardMapping()
                                                   : Tunings::parseKBMData(mappingText);
                // Validate together before replacing the active tuning.
                (void)Tunings::Tuning(scale, mapping);
                synth.storage.retuneAndRemapToScaleAndMapping(scale, mapping);
            }
            catch (const Tunings::TuningError &e)
            {
                throw std::invalid_argument(e.what());
            }
        });
    }

    JNIEXPORT jstring JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_formula(JNIEnv *env, jclass,
                                                                             jlong handle,
                                                                             jint scene, jint lfo)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(lfo, n_lfos);
            return javaText(env, patch.formulamods[scene][lfo].formulaString);
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_setFormula(JNIEnv *env, jclass,
                                                                             jlong handle,
                                                                             jint scene, jint lfo,
                                                                             jstring code)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(lfo, n_lfos);
            namespace formula = Surge::Formula;
            FormulaModulatorStorage candidate;
            candidate.setFormula(readText(env, code));
            formula::EvaluatorState state{};
            formula::setupEvaluatorStateFrom(state, patch, scene);
            formula::prepareForEvaluation(&synth.storage, &candidate, state, true);
            if (state.isvalid)
            {
                float outputs[formula::max_formula_outputs]{};
                formula::valueAt(0, 0, &synth.storage, &candidate, &state, outputs);
            }
            formula::cleanEvaluatorState(state);
            formula::removeFunctionsAssociatedWith(&synth.storage, &candidate);
            if (!state.isvalid || state.raisedError || !state.isFinite)
                throw std::invalid_argument(state.error ? *state.error : "Invalid formula");
            auto &current = patch.formulamods[scene][lfo];
            formula::removeFunctionsAssociatedWith(&synth.storage, &current);
            current = std::move(candidate);
            patch.isDirty = true;
        });
    }

    JNIEXPORT jstring JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_wavetableScript(
        JNIEnv *env, jclass, jlong handle, jint scene, jint osc)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(osc, n_oscs);
            auto &oscillator = patch.scene[scene].osc[osc];
            return javaText(env, oscillator.wavetable_script);
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_setWavetablePcm(
        JNIEnv *env, jclass, jlong handle, jint scene, jint osc, jint frameSize,
        jfloatArray samples)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            checkIndex(scene, n_scenes);
            checkIndex(osc, n_oscs);
            require(samples && frameSize >= 32 && frameSize <= 2048 &&
                        (frameSize & (frameSize - 1)) == 0,
                    "Invalid wavetable frame size");
            const auto count = env->GetArrayLength(samples);
            require(count > 0 && count % frameSize == 0 && count / frameSize <= 256,
                    "Invalid wavetable frame count");
            std::vector<float> buffer(count);
            env->GetFloatArrayRegion(samples, 0, count, buffer.data());
            for (const auto sample : buffer)
                require(std::isfinite(sample) && std::abs(sample) <= 1, "Invalid wavetable sample");
            wt_header header{};
            header.n_samples = frameSize;
            header.n_tables = static_cast<unsigned short>(count / frameSize);
            auto &oscillator = instance.synth.storage.getPatch().scene[scene].osc[osc];
            require(oscillator.wt.BuildWT(buffer.data(), header, false), "Invalid wavetable PCM");
            oscillator.wt.current_id = -1;
            oscillator.wavetable_display_name = "PCM";
            oscillator.wavetable_script.clear();
            activateWavetable(instance, oscillator);
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_setWavetableScript(
        JNIEnv *env, jclass, jlong handle, jint scene, jint osc, jstring code, jint resolutionBase,
        jint frames)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto &patch = synth.storage.getPatch();
            checkIndex(scene, n_scenes);
            checkIndex(osc, n_oscs);
            auto &oscillator = patch.scene[scene].osc[osc];
            generateWave(synth, oscillator, readText(env, code), resolutionBase, frames);
            activateWavetable(instance, oscillator);
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_setMpe(JNIEnv *env, jclass,
                                                                         jlong handle,
                                                                         jboolean enabled)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            synth.mpeEnabled = enabled;
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_noteExpression(
        JNIEnv *env, jclass, jlong handle, jint noteId, jint type, jfloat value)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            checkIndex(type, SurgeVoice::numNoteExpressionTypes);
            require(noteId >= 0 && value >= (type == SurgeVoice::PITCH ? -120.f : 0.f) &&
                        value <= (type == SurgeVoice::PITCH    ? 120.f
                                  : type == SurgeVoice::VOLUME ? 4.f
                                                               : 1.f),
                    "Invalid note expression");
            synth.setNoteExpression(static_cast<SurgeVoice::NoteExpressionType>(type), noteId, -1,
                                    -1, value);
        });
    }

    JNIEXPORT jbyteArray JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_saveRaw(JNIEnv *env, jclass,
                                                                                jlong handle)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            synth.processAudioThreadOpsWhenAudioEngineUnavailable();
            // The patch owns this allocation and frees it on its next save or destruction.
            void *data = nullptr;
            const auto size = synth.saveRaw(&data);
            auto result = env->NewByteArray(static_cast<jsize>(size));
            if (result)
                env->SetByteArrayRegion(result, 0, static_cast<jsize>(size),
                                        static_cast<jbyte *>(data));
            return result;
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_loadRaw(JNIEnv *env, jclass,
                                                                          jlong handle,
                                                                          jbyteArray data)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            const auto length = data ? env->GetArrayLength(data) : 0;
            require(length > static_cast<int>(sizeof(sst::io::patch_header)),
                    "Missing Surge state");
            std::vector<jbyte> buffer(length);
            env->GetByteArrayRegion(data, 0, length, buffer.data());
            sst::io::patch_header header{};
            std::memcpy(&header, buffer.data(), sizeof(header));
            namespace endian = sst::basic_blocks::mechanics;
            const auto xmlSize = endian::endian_read_int32LE(header.xmlsize);
            require(std::memcmp(header.tag, "sub3", 4) == 0 && xmlSize > 0,
                    "Invalid Surge state header");
            uint64_t required = sizeof(header) + xmlSize;
            for (auto &sc : header.wtsize)
                for (auto wt : sc)
                    required += static_cast<uint32_t>(endian::endian_read_int32LE(wt));
            require(required <= buffer.size(), "Truncated Surge state");
            synth.loadRaw(buffer.data(), length);
            instance.resetBuffers();
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_savePatch(JNIEnv *env, jclass,
                                                                            jlong handle,
                                                                            jstring path)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            auto &synth = instance.synth;
            auto destination = readPath(env, path);
            synth.processAudioThreadOpsWhenAudioEngineUnavailable();
            synth.savePatchToPath(destination, false);
            if (!instance.completePatch(destination))
                throw std::runtime_error("Incomplete Surge patch write");
        });
    }
    JNIEXPORT jlong JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_create(JNIEnv *env, jclass,
                                                                          jint rate,
                                                                          jstring dataPath)
    {
        return invoke(env, [&] {
            const auto data = readPath(env, dataPath);
            if (rate < 8000 || rate > 384000 ||
                !std::filesystem::is_directory(data / "patches_factory") ||
                !std::filesystem::is_directory(data / "wavetables"))
                throw std::invalid_argument(
                    "Invalid Surge sample rate or missing factory resources");
            auto instance = std::make_unique<Engine>(rate, data);
            const jlong handle = nextHandle.fetch_add(1);
            engines.emplace(handle, std::move(instance));
            return handle;
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_detach(JNIEnv *env, jclass,
                                                                         jlong handle)
    {
        invoke(env, [&] { transfer(handle, engines, detached); });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_attach(JNIEnv *env, jclass,
                                                                         jlong handle)
    {
        invoke(env, [&] { transfer(handle, detached, engines); });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_destroy(JNIEnv *env, jclass,
                                                                          jlong handle)
    {
        invoke(env, [&] {
            if (engines.erase(handle))
                return;
            EngineMap::node_type released;
            std::lock_guard lock(handoffMutex);
            released = detached.extract(handle);
        });
    }

    JNIEXPORT jboolean JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_loadPatch(JNIEnv *env, jclass,
                                                                                jlong handle,
                                                                                jstring path)
    {
        return invoke(env, [&] { return engine(handle).loadPatch(readPath(env, path)); });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_processNotes(
        JNIEnv *env, jclass, jlong handle, jobject events, jint count, jobject pcm, jint frames,
        jobject ids)
    {
        invoke(env, [&] {
            auto &instance = engine(handle);
            if (frames < 1 || frames > maxFrames || count < 0 || count > maxEvents)
                throw std::invalid_argument("Invalid Surge frame or MIDI event count");
            auto output = directBuffer(env, pcm, frames * 2 * sizeof(float));
            std::array<TimedEvent, maxEvents> batch;
            auto bytes =
                count ? static_cast<const char *>(directBuffer(env, events, count * sizeof(Event)))
                      : nullptr;
            auto noteIds =
                ids ? static_cast<const char *>(directBuffer(env, ids, count * sizeof(jint)))
                    : nullptr;
            int previous = 0;
            for (int i = 0; i < count; ++i)
            {
                auto &event = batch[i];
                std::memcpy(static_cast<Event *>(&event), bytes + i * sizeof(Event), sizeof(Event));
                if (noteIds)
                    std::memcpy(&event.noteId, noteIds + i * sizeof(jint), sizeof(jint));
                if (event.noteId < -1 || event.frame < previous || event.frame >= frames ||
                    event.status < 0x80 || event.status > 0xef || (event.status & 0xf0) == 0xc0 ||
                    event.data1 < 0 || event.data1 > 127 || event.data2 < 0 || event.data2 > 127)
                    throw std::invalid_argument("Invalid or out-of-order Surge MIDI event");
                previous = event.frame;
            }
            instance.render(batch.data(), count, output, frames);
        });
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_process(
        JNIEnv *env, jclass cls, jlong handle, jobject events, jint count, jobject pcm, jint frames)
    {
        Java_com_dfdyz_dpiano_client_audio_SurgeSynth_processNotes(env, cls, handle, events, count, pcm,
                                                            frames, nullptr);
    }

    JNIEXPORT void JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_setParameter(JNIEnv *env, jclass,
                                                                               jlong handle,
                                                                               jint index,
                                                                               jfloat value)
    {
        invoke(env, [&] {
            if (!std::isfinite(value) || value < 0 || value > 1)
                throw std::invalid_argument("Expected a normalized Surge parameter in [0, 1]");
            auto &instance = engine(handle);
            updateParameter(instance, index, value);
        });
    }

    JNIEXPORT jint JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_parameterCount(JNIEnv *env,
                                                                                 jclass,
                                                                                 jlong handle)
    {
        return invoke(env, [&] {
            return static_cast<jint>(engine(handle).synth.storage.getPatch().param_ptr.size());
        });
    }

    JNIEXPORT jfloat JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_getParameter(JNIEnv *env,
                                                                                 jclass,
                                                                                 jlong handle,
                                                                                 jint index)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            return instance.synth.getParameter01(instance.parameter(index));
        });
    }

    JNIEXPORT jstring JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_parameterName(JNIEnv *env,
                                                                                   jclass,
                                                                                   jlong handle,
                                                                                   jint index)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            char text[TXT_SIZE]{};
            instance.synth.getParameterName(instance.parameter(index), text);
            return env->NewStringUTF(text);
        });
    }

    JNIEXPORT jstring JNICALL Java_com_dfdyz_dpiano_client_audio_SurgeSynth_parameterDisplay(JNIEnv *env,
                                                                                      jclass,
                                                                                      jlong handle,
                                                                                      jint index)
    {
        return invoke(env, [&] {
            auto &instance = engine(handle);
            char text[TXT_SIZE]{};
            instance.synth.getParameterDisplay(instance.parameter(index), text);
            return env->NewStringUTF(text);
        });
    }
}
