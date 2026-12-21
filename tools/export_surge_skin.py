"""Export Surge XT SkinModel connectors and skin overrides for the ApricityUI overview."""

import argparse
import re
from pathlib import Path
from xml.etree import ElementTree

MOD = Path(__file__).resolve().parents[1]
DEFAULT_SOURCE = MOD / "vendor/surge"
if not (DEFAULT_SOURCE / "CMakeLists.txt").is_file():
    DEFAULT_SOURCE = MOD.parent / "surge"
DEFAULT_OUTPUT = MOD / "src/main/ui/surge/connectors.tsv"


def read_skin(path):
    root = ElementTree.parse(path).getroot()
    classes = {c.get("name"): c.get("parent") for c in root.findall("component-classes/class")}
    overrides = {}
    for control in root.findall("controls/control"):
        values = dict(control.attrib)
        if "class" in values:
            values["class"] = classes.get(values["class"], values["class"])
        overrides[values["ui_identifier"]] = values
    return overrides


def connectors(source, overrides):
    model = (source / "src/common/SkinModel.cpp").read_text(encoding="utf8")
    impl = (source / "src/common/SkinModelImpl.cpp").read_text(encoding="utf8")
    helpers = {}
    for method, body in re.findall(r"Connector::(as\w+)\(\) noexcept\s*\{([^}]+)\}", impl):
        component = re.search(r"defaultComponent = Components::(\w+)", body)
        size = re.findall(r"payload->(?:w|h) = (\d+);", body)
        if component and len(size) == 2:
            helpers[method] = (component[1], *map(int, size))
    pattern = r'Connector\("([\w.]+)",\s*(\d+),\s*(\d+)([^)]*)\)([^;]*);'
    for uid, x, y, args, modifiers in re.findall(pattern, model):
        override = overrides.get(uid, {})
        parent = re.search(r'\.inParent\("([\w.]+)"\)', modifiers)
        parent = parent[1] if parent else "-"
        component = re.search(r"Components::(\w+)", args)
        component = component[1] if component else "Slider"
        vertical = "asVertical()" in modifiers or parent == "lfo.envelope.panel"
        dims = re.findall(r",\s*(\d+)", args)
        if dims:
            width, height = map(int, dims)
        elif component == "Slider":
            # SurgeGUIEditor.cpp assigns bounds to ModulatableSlider by orientation.
            width, height = (22, 84) if vertical else (140, 26)
        else:
            width, height = 0, 0
        for helper, values in helpers.items():
            if helper + "()" in modifiers:
                component, width, height = values
        yield (uid, parent, override.get("x", x), override.get("y", y), override.get("w", width),
               override.get("h", height), "V" if vertical else "H", override.get("class", component))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, default=DEFAULT_SOURCE)
    parser.add_argument("--skin", type=Path)
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT)
    args = parser.parse_args()
    skin = args.skin or args.source / "resources/data/skins/dark-mode.surge-skin/skin.xml"
    rows = list(connectors(args.source, read_skin(skin)))
    ids = {row[0] for row in rows}
    if len(ids) != len(rows) or any(row[1] != "-" and row[1] not in ids for row in rows):
        raise ValueError("Duplicate or unresolved connector")
    args.output.write_text("".join("\t".join(map(str, row)) + "\n" for row in rows), encoding="utf8", newline="\n")
    print(f"Exported {len(rows)} connectors from {skin.name}")


if __name__ == "__main__":
    main()
