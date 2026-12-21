
# lca-dussek-piano

After cloning, initialize the Dussek and Surge XT Git submodules. The preparation script checks out the Surge revision recorded by the parent repository and initializes the 17 dependencies used by the headless engine.

```sh
git submodule update --init vendor/dussek vendor/surge
python tools/prepare_surge.py
```

Use JDK 21, Rust supporting edition 2024, CMake 3.22+ and a C++20 compiler. Run these tasks once for the current platform (use `.\gradlew.bat` on Windows).

```sh
./gradlew buildDussekNative
./gradlew buildSurgeNative
./gradlew build
```

For Java and UI changes run `./gradlew build`. Both native outputs survive `clean`. Rerun the corresponding native task after changing Rust, C++, JNI bindings or bundled Surge data. The first CMake configure fetches a pinned dr_flac header. Windows x86_64 is tested. `-PserverOnly` omits the Surge client library and bundle.

Gradle, CMake and the skin exporter default to `vendor/surge`. An alternate checkout can be verified with `python tools/prepare_surge.py --check ../surge` and selected with `-PsurgeSource=../surge`. Regenerate the editor connector table with `python tools/export_surge_skin.py` when updating the upstream skin. Run all three in-game scenarios with `./gradlew runUiTest -PldTest=group:dussek_piano` or select one with `-PldTest=conductor`, `-PldTest=grand_a` or `-PldTest=surge_xt`.

Place Surge XT from the concert tab and open the instrument to play or edit its patch. Factory presets and shared edits are stored with the instrument. The parameter card copies those settings. The tuning lever applies a card held in the offhand to the same instrument type. Local FXP files and scripts belong in `config/dussek_piano/surge/local`. Export local work before leaving the world. Custom PCM tables use content hashes and a client cache for transfer between worlds.

### Conductor and profiles

Select Surge XT or Dussek on a YWZJ MIDI conductor part to edit its sound. Each player has independent settings per MIDI filename, part index, track name and instrument type. Performers on the same part share settings. A nearby keyboard supplies position and animation. A unique factory preset matching the track name initializes a new Surge part.

World profiles use extensionless UUID files under `lca_daw/surge_cfg` and `lca_daw/dussek_cfg`. Export and upload through the conductor or aim at a placed instrument and run `/lca_daw export <name>` or `/lca_daw upload <name>`. Both use `config/lca_daw/profiles/`. Shared profiles contain structured edits and reference custom PCM tables by hash. Raw FXP and script snapshots stay local.

Private single-player hosts can upload. Multiplayer uploads default to disabled. Set `allowProfileUploads = true` and list trusted player UUID strings in `trustedUploadPlayers` in `config/dussek_piano-server.toml` to enable them. On remote servers without write access, local edits persist under `config/lca_daw/local/`. Listeners hear the server profile or the initial preset.

Installation information
=======

This template repository can be directly cloned to get you started with a new
mod. Simply create a new repository cloned from this one, by following the
instructions provided by [GitHub](https://docs.github.com/en/repositories/creating-and-managing-repositories/creating-a-repository-from-a-template).

Once you have your clone, simply open the repository in the IDE of your choice. The usual recommendation for an IDE is either IntelliJ IDEA or Eclipse.

If at any point you are missing libraries in your IDE, or you've run into problems you can
run `gradlew --refresh-dependencies` to refresh the local cache. `gradlew clean` to reset everything 
{this does not affect your code} and then start the process again.

Mapping Names:
============
By default, the MDK is configured to use the official mapping names from Mojang for methods and fields 
in the Minecraft codebase. These names are covered by a specific license. All modders should be aware of this
license. For the latest license text, refer to the mapping file itself, or the reference copy here:
https://github.com/NeoForged/NeoForm/blob/main/Mojang.md

Additional Resources: 
==========
Community Documentation: https://docs.neoforged.net/  
NeoForged Discord: https://discord.neoforged.net/
