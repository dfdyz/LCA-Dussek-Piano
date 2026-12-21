"""Install the headless Surge XT sources used by Gradle, or check an existing tree."""

import argparse
import subprocess
from pathlib import Path

PIN = "766243b35c4791c0484bf3adade0fed8dc45359d"
UPSTREAM = "https://github.com/surge-synthesizer/surge.git"
DEST = Path(__file__).resolve().parents[1] / "vendor/surge"
MODULES = [
    "libs/PEGTL", "libs/eurorack/eurorack", "libs/fmt", "libs/luajitlib/LuaJIT",
    "libs/luajitlib/cmake", "libs/pffft", "libs/r8brain-free-src", "libs/simde",
    "libs/sst/sst-basic-blocks", "libs/sst/sst-cmake", "libs/sst/sst-cpputils",
    "libs/sst/sst-effects", "libs/sst/sst-filters", "libs/sst/sst-plugininfra",
    "libs/sst/sst-waveshapers", "libs/tuning-library", "libs/zstd",
]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", type=Path, help="verify a source directory without fetching")
    args = parser.parse_args()
    source = args.check or DEST
    git = ["git", "-C", str(source)]
    if not args.check and not source.exists():
        subprocess.run(["git", "clone", "--no-checkout", "--filter=blob:none", UPSTREAM, str(source)], check=True)
        subprocess.run(git + ["checkout", "--detach", PIN], check=True)
    if subprocess.check_output(git + ["rev-parse", "HEAD"], text=True).strip() != PIN:
        raise SystemExit(f"Expected {PIN} in {source}. Check the existing checkout.")
    if not args.check:
        subprocess.run(git + ["submodule", "update", "--init", "--jobs", "4", "--", *MODULES], check=True)
    status = subprocess.check_output(git + ["submodule", "status", "--", *MODULES], text=True)
    if any(not line.startswith(" ") for line in status.splitlines()):
        raise SystemExit(status)
    print(f"Surge XT {PIN}, {len(MODULES)} modules verified at {source}")


if __name__ == "__main__":
    main()
