"""Install the headless Surge XT sources used by Gradle, or check an existing tree."""

import argparse
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SUBMODULE = "vendor/surge"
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
    parent = ["git", "-C", str(ROOT)]
    pin = subprocess.check_output(parent + ["rev-parse", ":" + SUBMODULE], text=True).strip()
    if not args.check:
        subprocess.run(parent + ["submodule", "update", "--init", "--", SUBMODULE], check=True)
    source = args.check or ROOT / SUBMODULE
    git = ["git", "-C", str(source)]
    if subprocess.check_output(git + ["rev-parse", "HEAD"], text=True).strip() != pin:
        raise SystemExit(f"Expected {pin} in {source}. Check the existing checkout.")
    if not args.check:
        subprocess.run(git + ["submodule", "update", "--init", "--jobs", "4", "--", *MODULES], check=True)
    status = subprocess.check_output(git + ["submodule", "status", "--", *MODULES], text=True)
    if any(not line.startswith(" ") for line in status.splitlines()):
        raise SystemExit(status)
    print(f"Surge XT {pin}, {len(MODULES)} modules verified at {source}")


if __name__ == "__main__":
    main()
