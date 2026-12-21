# Surge XT dedicated server tests

## Reproduce with two clients

1. Follow the [build instructions](README.md) and run `.\gradlew.bat build` from the mod directory on Windows. Install the full mod JAR from `build/libs` and YWZJ MIDI 2.2.0 in a dedicated server and two independent client game directories. Use Minecraft 1.21.1 and NeoForge 21.1.268 throughout. Start a fresh creative world on `127.0.0.1` with a free port and use two different test players A and B.
2. On A, create `config/dussek_piano/surge/local` and run this Python script from that directory to make the test files.

```python
import math
from pathlib import Path
import struct
import wave

with wave.open('test.wav', 'wb') as wav:
    wav.setparams((1, 2, 48000, 0, 'NONE', 'NONE'))
    wav.writeframes(b''.join(
        struct.pack('<h', int(30000 * math.sin(i * math.pi / 1024)))
        for i in range(65536)
    ))
Path('bad.wav').write_bytes(Path('test.wav').read_bytes()[:45])
```

3. Join as A and place two Surge XT instruments close together. On the first, choose `Winds/Flute 1.fxp` from the factory presets, adjust a parameter and set the tempo to 126 BPM. In the oscillator wave tools enter `bad.wav` and press **Share**. Expect an import error. Then share `test.wav` from scene A, oscillator 1. The **Local** button switches to local editing. If needed, reselect the factory preset before sharing.
4. Check for a 262,148-byte file in `world/data/dussek_piano/surge` on the server. Join as B with an empty wave cache, approach the instruments and inspect the first one. Expect the same patch and settings. The file under B's `config/dpiano/surge/waves` should match A's cache and the server file. Use PowerShell `Get-FileHash -Algorithm SHA256 <path>` on each copy. The name and digest should equal `c78d9f81a325509713e70015fa0d94c8485a075b1f3b64aa239683da1429d0a0`. This digest covers the little-endian frame length followed by the float32 samples.
5. As B, use a blank parameter card in the main hand on the first instrument. Move the filled card to the offhand and use the tuning lever in the main hand on the second instrument. Verify its patch, wave and edits match. Change the first instrument again as A and confirm B sees the change on the first instrument alone.
6. For a cross-world test, stop the server with B holding the filled card and lever. Initialize a second disposable world on a separate server and stop it. Copy only B's `world/playerdata/<uuid>.dat` into its player data directory. Use the same B account and cached waves. Join the new world, place a fresh Surge XT and apply the card. Verify the server receives the same wave file and the instrument restores the edits.
7. For a manual retry test, use a fresh B game directory and repeat step 4. Before B approaches, temporarily move the server wave file outside the wave directory. After the first missing-file warning, restore it within a few seconds. Keep B in range and verify the cache fills without reconnecting.

## Development run on 2026-12-21

Windows x64, JDK 21.0.13.1, Minecraft 1.21.1, NeoForge 21.1.268 and YWZJ MIDI 2.2.0. The runs used isolated development class copies with temporary tick probes in real client and dedicated server JVMs. The probes invoked the sync and interaction APIs directly. The packaged JAR and manual UI sequence above require separate verification. Probe markers are specific to the development runs.

| Case | Observed result |
| --- | --- |
| Late join and conflicts | A selected Flute 1. Two writes to slot 4 in one batch (0.5 then 0.75) produced one parameter edit alongside tempo 126. B joined at revision 3 with the wave and saw A's revision 4 change to 0.25. B submitted tempo 90 against revision 0. Both revision 4 and tempo 126 held. |
| Controls | A sent CC64, pitch bend and transport. B's sound session received transport. A channel 15 program change with index 4 selected `Basses/Bass 4.fxp` in the fresh world. Audio output for CC64 and pitch bend was outside these assertions. |
| Card recovery | After moving the original server wave aside, applying the card restored the file from B and reproduced the source edits. A separate fresh-world run using only B's player data and cached synthetic sine wave also passed. The synthetic wave SHA-256 was `d3a010d401bd557077873c361dec53409bd0dbd7c3228d34a50cf1b350fdfd60`. |
| Wave import and transfer | Parsed Surge's `Basic/Sine Octaves.wt` and the PCM16 WAV above. Rejected the truncated WAV and a one-sample array for a 64-sample frame. The WAV yielded 32 frames of 2,048 samples, sent in 11 chunks. SHA-256 matched across both clients, the original server file and its restored copy. |
| Retry | The server hid the wave for 66 ticks when B joined. The first download logged a missing-file warning. B retrieved the wave after restoration and completed the card and conflict checks. |
| Incomplete upload | The probe sent just the first 24 KiB of an upload. The server's 20-tick sweep cleared the partial buffer after its age exceeded 600 ticks (`PROBE_EXPIRED 24576`). No temporary wave files remained. The server saved all dimensions at shutdown. |
