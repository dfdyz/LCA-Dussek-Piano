// SPDX-License-Identifier: GPL-3.0-or-later
#include "SurgeStorage.h"
#include "WavetableScriptEvaluator.h"
#include <atomic>
#include <cstring>
#include <fstream>
#include <iostream>
#include <thread>

namespace
{
void generate(SurgeStorage &storage, const fs::path &source, const fs::path &target)
{
    namespace script = Surge::WavetableScript;
    auto osc = std::make_unique<OscillatorStorage>();
    std::string error;
    if (!script::LuaWTEvaluator::loadWtscriptMetadata(source, &storage, osc.get(), &error))
        throw std::runtime_error(error);
    script::LuaWTEvaluator evaluator;
    evaluator.setStorage(&storage);
    evaluator.setErrorOut(&error);
    evaluator.setScript(osc->wavetable_script);
    evaluator.setResolution(script::resolutionForResBase(osc->wavetable_script_res_base));
    evaluator.setFrameCount(osc->wavetable_script_nframes);
    evaluator.setSnapshotBundle(script::SnapshotBundle::build(*osc));
    auto wave = evaluator.populateWavetable();
    if (!wave.ok || !wave.samples || !error.empty())
        throw std::runtime_error(error.empty() ? "Failed to generate factory wave" : error);
    std::memcpy(wave.header.tag, "vawt", 4);
    fs::create_directories(target.parent_path());
    auto temp = target;
    temp += ".tmp";
    std::ofstream out(temp, std::ios::binary);
    out.exceptions(std::ios::failbit | std::ios::badbit);
    out.write(reinterpret_cast<char *>(&wave.header), sizeof(wave.header));
    out.write(reinterpret_cast<char *>(wave.samples.get()),
              wave.header.n_samples * wave.header.n_tables * sizeof(float));
    out.close();
    std::string metadata;
    if (!storage.load_wt_wt(temp.u8string(), &osc->wt, metadata))
        throw std::runtime_error("Failed to read generated wave");
    for (size_t i = 0; i < wave.frames.size(); ++i)
        if (std::memcmp(wave.frames[i].data(), osc->wt.TableF32WeakPointers[0][i],
                        wave.header.n_samples * sizeof(float)))
            throw std::runtime_error("Factory wave sample mismatch");
    fs::rename(temp, target);
}
} // namespace

int main(int argc, char **argv)
{
    if (argc != 3)
        return 1;
    const fs::path root = fs::u8path(argv[1]);
    const fs::path cache = fs::u8path(argv[2]);
    std::vector<std::pair<fs::path, fs::path>> files;
    for (auto &entry : fs::recursive_directory_iterator(root))
    {
        if (entry.path().extension() != ".wtscript")
            continue;
        auto target = cache / entry.path().lexically_relative(root).replace_extension(".wt");
        if (!fs::exists(target) || fs::last_write_time(target) < entry.last_write_time())
            files.emplace_back(entry.path(), target);
    }
    std::atomic<size_t> next{};
    std::atomic<bool> failed{};
    std::vector<std::jthread> workers;
    for (size_t i = 0; i < std::min<size_t>(files.size(), 6); ++i)
        workers.emplace_back([&] {
            SurgeStorage::SurgeStorageConfig config;
            config.suppliedDataPath = root.parent_path().u8string();
            config.createUserDirectory = false;
            config.scanWavetableAndPatches = false;
            auto storage = std::make_unique<SurgeStorage>(config);
            while (!failed)
            {
                auto index = next++;
                if (index >= files.size())
                    break;
                const auto &[file, target] = files[index];
                try
                {
                    generate(*storage, file, target);
                    std::cout << "Verified " << file.filename() << std::endl;
                }
                catch (const std::exception &error)
                {
                    std::cerr << file << ": " << error.what() << std::endl;
                    failed = true;
                }
            }
        });
    workers.clear();
    return failed ? 1 : 0;
}
