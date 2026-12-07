#!/usr/bin/env python3
"""Convert Lucide SVG icons to Android VectorDrawable XML (stdlib only).

Usage:
  python3 -I scripts/lucide_to_vector.py <lucide-icons-dir> <output-dir> <icon-name> [<icon-name> ...]
  python3 -I scripts/lucide_to_vector.py --self-test

<lucide-icons-dir> is the `icons` folder of the unzipped Lucide release (lucide-icons-<version>.zip).
Each icon is written to <output-dir>/ic_lucide_<name>.xml (hyphens become underscores).
A name that is only a deprecated or renamed alias is found through the icon's .json file and still
written under the requested name. The viewport is 24, the stroke is #FF000000 with width 2 and round
cap/join, so the icon is tinted at the call site.

The script never skips anything silently: a missing icon, an element or attribute it does not handle,
or a root whose stroke style differs from the Lucide default makes it exit non-zero.
"""
import json
import math
import re
import sys
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path

SVG_NS = "{http://www.w3.org/2000/svg}"
ROOT_ATTRS = {
    "xmlns": None,
    "width": "24",
    "height": "24",
    "viewBox": "0 0 24 24",
    "fill": "none",
    "stroke": "currentColor",
    "stroke-width": "2",
    "stroke-linecap": "round",
    "stroke-linejoin": "round",
}
ELEMENT_ATTRS = {
    "path": {"d"},
    "circle": {"cx", "cy", "r"},
    "ellipse": {"cx", "cy", "rx", "ry"},
    "line": {"x1", "y1", "x2", "y2"},
    "polyline": {"points"},
    "polygon": {"points"},
    "rect": {"x", "y", "width", "height", "rx", "ry"},
}
ARG_COUNTS = {"M": 2, "L": 2, "H": 1, "V": 1, "C": 6, "S": 4, "Q": 4, "T": 2, "A": 7, "Z": 0}
NUMBER = re.compile(r"[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?")


class ConversionError(Exception):
    pass


def fmt(value):
    if not math.isfinite(value):
        raise ConversionError(f"non-finite number {value!r}")
    text = f"{value:.4f}".rstrip("0").rstrip(".")
    return "0" if text in ("", "-0") else text


def tokenize_path(d):
    """Split path data into (command, [numbers]) groups, reading arc flags as single digits."""
    pos, n = 0, len(d)
    out = []
    separators = " ,\t\r\n"

    def skip(at):
        while at < n and d[at] in separators:
            at += 1
        return at

    while True:
        pos = skip(pos)
        if pos >= n:
            break
        cmd = d[pos]
        pos += 1
        if cmd.upper() not in ARG_COUNTS:
            raise ConversionError(f"unsupported path command {cmd!r}")
        count = ARG_COUNTS[cmd.upper()]
        if count == 0:
            out.append((cmd, []))
            continue
        first = True
        while True:
            group = []
            for index in range(count):
                pos = skip(pos)
                if cmd.upper() == "A" and index in (3, 4):
                    if pos >= n or d[pos] not in "01":
                        raise ConversionError(f"bad arc flag in {d!r}")
                    group.append(float(d[pos]))
                    pos += 1
                    continue
                match = NUMBER.match(d, pos)
                if not match:
                    raise ConversionError(f"bad number at {pos} in {d!r}")
                group.append(float(match.group()))
                pos = match.end()
            # Extra coordinate pairs after M/m are implicit lineto commands.
            letter = cmd if first or cmd not in "Mm" else ("L" if cmd == "M" else "l")
            out.append((letter, group))
            first = False
            pos = skip(pos)
            if pos >= n or d[pos].isalpha():
                break
    return out


def path_data(d):
    parts = []
    for cmd, args in tokenize_path(d):
        parts.append(cmd + " ".join(fmt(a) for a in args) if args else cmd)
    return " ".join(parts)


def number(element, name, default=None):
    raw = element.get(name)
    if raw is None:
        if default is None:
            raise ConversionError(f"<{local(element)}> is missing {name}")
        return default
    if not NUMBER.fullmatch(raw.strip()):
        raise ConversionError(f"<{local(element)}> {name}={raw!r} is not a plain number")
    return float(raw)


def local(element):
    return element.tag.replace(SVG_NS, "")


def ellipse_path(cx, cy, rx, ry):
    return (
        f"M{fmt(cx - rx)} {fmt(cy)} a{fmt(rx)} {fmt(ry)} 0 1 0 {fmt(2 * rx)} 0 "
        f"a{fmt(rx)} {fmt(ry)} 0 1 0 {fmt(-2 * rx)} 0 Z"
    )


def rect_path(x, y, w, h, rx, ry):
    rx, ry = min(rx, w / 2), min(ry, h / 2)
    if rx <= 0 or ry <= 0:
        return f"M{fmt(x)} {fmt(y)} h{fmt(w)} v{fmt(h)} h{fmt(-w)} Z"
    return (
        f"M{fmt(x + rx)} {fmt(y)} h{fmt(w - 2 * rx)} a{fmt(rx)} {fmt(ry)} 0 0 1 {fmt(rx)} {fmt(ry)} "
        f"v{fmt(h - 2 * ry)} a{fmt(rx)} {fmt(ry)} 0 0 1 {fmt(-rx)} {fmt(ry)} "
        f"h{fmt(-(w - 2 * rx))} a{fmt(rx)} {fmt(ry)} 0 0 1 {fmt(-rx)} {fmt(-ry)} "
        f"v{fmt(-(h - 2 * ry))} a{fmt(rx)} {fmt(ry)} 0 0 1 {fmt(rx)} {fmt(-ry)} Z"
    )


def points_path(raw, close):
    nums = [float(m.group()) for m in NUMBER.finditer(raw)]
    leftovers = NUMBER.sub("", raw).replace(",", "").strip()
    if leftovers or len(nums) < 4 or len(nums) % 2:
        raise ConversionError(f"bad points list {raw!r}")
    pairs = [(nums[i], nums[i + 1]) for i in range(0, len(nums), 2)]
    text = "M" + " ".join(f"{fmt(x)} {fmt(y)}" for x, y in pairs[:1])
    text += "".join(f" L{fmt(x)} {fmt(y)}" for x, y in pairs[1:])
    return text + (" Z" if close else "")


def is_filled(element):
    """Lucide only uses fill="currentColor" (a dot) or fill="none"; anything else is refused."""
    fill = element.get("fill", "none")
    if fill not in ("none", "currentColor"):
        raise ConversionError(f"unsupported fill {fill!r} on <{local(element)}>")
    return fill == "currentColor"


def element_path(element):
    tag = local(element)
    if tag not in ELEMENT_ATTRS:
        raise ConversionError(f"unsupported element <{tag}>")
    if len(element) or (element.text or "").strip():
        raise ConversionError(f"<{tag}> has child elements or text")
    extra = set(element.attrib) - ELEMENT_ATTRS[tag] - {"fill"}
    if extra:
        raise ConversionError(f"unsupported attribute(s) {sorted(extra)} on <{tag}>")
    if tag == "path":
        d = element.get("d")
        if not d:
            raise ConversionError("<path> has no d")
        return path_data(d)
    if tag == "circle":
        r = number(element, "r")
        return ellipse_path(number(element, "cx", 0.0), number(element, "cy", 0.0), r, r)
    if tag == "ellipse":
        return ellipse_path(
            number(element, "cx", 0.0), number(element, "cy", 0.0), number(element, "rx"), number(element, "ry")
        )
    if tag == "line":
        return (
            f"M{fmt(number(element, 'x1', 0.0))} {fmt(number(element, 'y1', 0.0))} "
            f"L{fmt(number(element, 'x2', 0.0))} {fmt(number(element, 'y2', 0.0))}"
        )
    if tag in ("polyline", "polygon"):
        return points_path(element.get("points", ""), tag == "polygon")
    rx = number(element, "rx", -1.0)
    ry = number(element, "ry", -1.0)
    if rx < 0 and ry < 0:
        rx = ry = 0.0
    elif rx < 0:
        rx = ry
    elif ry < 0:
        ry = rx
    return rect_path(
        number(element, "x", 0.0), number(element, "y", 0.0), number(element, "width"), number(element, "height"), rx, ry
    )


def svg_to_vector(svg_text):
    root = ET.fromstring(svg_text)
    if local(root) != "svg":
        raise ConversionError("root element is not <svg>")
    missing = [name for name, expected in ROOT_ATTRS.items() if expected is not None and name not in root.attrib]
    if missing:
        raise ConversionError(f"root is missing {sorted(missing)}")
    for name, value in root.attrib.items():
        if name not in ROOT_ATTRS:
            raise ConversionError(f"unsupported root attribute {name!r}")
        expected = ROOT_ATTRS[name]
        if expected is not None and value != expected:
            raise ConversionError(f"root {name}={value!r}, expected {expected!r}")
    paths = [(element_path(child), is_filled(child)) for child in root]
    if not paths:
        raise ConversionError("icon has no shapes")
    lines = [
        '<?xml version="1.0" encoding="utf-8"?>',
        '<vector xmlns:android="http://schemas.android.com/apk/res/android"',
        '    android:width="24dp"',
        '    android:height="24dp"',
        '    android:viewportWidth="24"',
        '    android:viewportHeight="24">',
    ]
    for data, filled in paths:
        lines += [
            "    <path",
            f'        android:pathData="{data}"',
            *(['        android:fillColor="#FF000000"'] if filled else []),
            '        android:strokeColor="#FF000000"',
            '        android:strokeWidth="2"',
            '        android:strokeLineCap="round"',
            '        android:strokeLineJoin="round" />',
        ]
    lines.append("</vector>")
    return "\n".join(lines) + "\n"


def find_icon(icons_dir, name):
    direct = icons_dir / f"{name}.svg"
    if direct.is_file():
        return direct
    for meta in sorted(icons_dir.glob("*.json")):
        try:
            aliases = json.loads(meta.read_text(encoding="utf-8")).get("aliases", [])
        except (OSError, ValueError):
            continue
        for alias in aliases:
            alias_name = alias.get("name") if isinstance(alias, dict) else alias
            if alias_name == name and meta.with_suffix(".svg").is_file():
                return meta.with_suffix(".svg")
    return None


def convert(icons_dir, out_dir, names):
    icons_dir, out_dir = Path(icons_dir), Path(out_dir)
    if not icons_dir.is_dir():
        raise ConversionError(f"{icons_dir} is not a directory")
    out_dir.mkdir(parents=True, exist_ok=True)
    failures = []
    for name in names:
        source = find_icon(icons_dir, name)
        if source is None:
            failures.append(f"{name}: no such icon (or alias) in {icons_dir}")
            continue
        try:
            xml = svg_to_vector(source.read_text(encoding="utf-8"))
        except (ConversionError, ET.ParseError) as error:
            failures.append(f"{name}: {error}")
            continue
        (out_dir / f"ic_lucide_{name.replace('-', '_')}.xml").write_text(xml, encoding="utf-8")
    return failures


def self_test():
    wrap = (
        '<svg xmlns="http://www.w3.org/2000/svg" width="24" height="24" viewBox="0 0 24 24" fill="none" '
        'stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">{}</svg>'
    )

    def single(body):
        xml = svg_to_vector(wrap.format(body))
        return re.findall(r'pathData="([^"]*)"', xml)

    # fill: only currentColor (a dot) turns into a fill, anything else is refused
    dot = svg_to_vector(wrap.format('<circle cx="1" cy="1" r=".5" fill="currentColor"/>'))
    assert 'android:fillColor="#FF000000"' in dot and "android:fillColor" not in svg_to_vector(
        wrap.format('<circle cx="1" cy="1" r="1"/>')
    )
    # circle, ellipse, line, polyline, polygon
    assert single('<circle cx="12" cy="12" r="10"/>') == ["M2 12 a10 10 0 1 0 20 0 a10 10 0 1 0 -20 0 Z"]
    assert single('<ellipse cx="12" cy="5" rx="9" ry="3"/>') == ["M3 5 a9 3 0 1 0 18 0 a9 3 0 1 0 -18 0 Z"]
    assert single('<line x1="4" y1="5" x2="6.5" y2="7"/>') == ["M4 5 L6.5 7"]
    assert single('<polyline points="22 12 18 12, 15 21"/>') == ["M22 12 L18 12 L15 21"]
    assert single('<polygon points="1 2 3 4 5 2"/>') == ["M1 2 L3 4 L5 2 Z"]
    # rect: square corners, rx only (ry follows), clamped radius
    assert single('<rect x="2" y="3" width="4" height="5"/>') == ["M2 3 h4 v5 h-4 Z"]
    rounded = single('<rect width="18" height="18" x="3" y="3" rx="2"/>')[0]
    assert rounded.startswith("M5 3 h14 a2 2 0 0 1 2 2 v14 a2 2 0 0 1 -2 2 h-14"), rounded
    assert single('<rect width="4" height="4" x="0" y="0" rx="9"/>')[0].startswith("M2 0 h0 a2 2 0 0 1 2 2")
    # path: relative/absolute, implicit repeats, compact arc flags, exponent-free decimals
    assert single('<path d="m7 11 2-2-2-2"/>') == ["m7 11 l2 -2 l-2 -2"]
    assert single('<path d="M1 2 3 4"/>') == ["M1 2 L3 4"]
    assert single('<path d="M.5.5-1 2"/>') == ["M0.5 0.5 L-1 2"]
    assert single('<path d="M4 4a2 2 0 011 1"/>') == ["M4 4 a2 2 0 0 1 1 1"]
    assert single('<path d="M10 11v6M3 6h18z"/>') == ["M10 11 v6 M3 6 h18 z"]
    # failures are loud
    for bad, label in (
        ('<g><path d="M0 0"/></g>', "unsupported element"),
        ('<path d="M0 0"><title>x</title></path>', "child element inside a shape"),
        ('<path d="M0 0">text</path>', "text inside a shape"),
        ('<path d="M0 0" fill="red"/>', "unsupported fill"),
        ('<path d="M0 0" opacity="1"/>', "unsupported attribute"),
        ('<path d="M0 0 X1 1"/>', "unsupported command"),
        ('<circle cx="1" cy="1"/>', "missing r"),
        ('<path d="M1e999 2"/>', "non-finite number"),
    ):
        try:
            svg_to_vector(wrap.format(bad))
        except ConversionError:
            continue
        raise AssertionError(f"expected failure for {label}")
    try:
        svg_to_vector(wrap.replace(' stroke-linejoin="round"', "").format('<path d="M0 0"/>'))
    except ConversionError:
        pass
    else:
        raise AssertionError("expected failure for missing root attribute")
    try:
        svg_to_vector(wrap.replace('stroke-width="2"', 'stroke-width="1"').format('<path d="M0 0"/>'))
    except ConversionError:
        pass
    else:
        raise AssertionError("expected failure for changed stroke width")
    # file level: direct name, alias through json, missing name, hyphen to underscore
    with tempfile.TemporaryDirectory() as tmp:
        icons = Path(tmp, "icons")
        out = Path(tmp, "out")
        icons.mkdir()
        (icons / "trash.svg").write_text(wrap.format('<path d="M3 6h18"/>'), encoding="utf-8")
        (icons / "trash.json").write_text(json.dumps({"aliases": [{"name": "trash-2"}]}), encoding="utf-8")
        assert convert(icons, out, ["trash", "trash-2"]) == []
        assert (out / "ic_lucide_trash.xml").is_file() and (out / "ic_lucide_trash_2.xml").is_file()
        assert len(convert(icons, out, ["nope"])) == 1
    print("self-test passed")


def main(argv):
    if argv == ["--self-test"]:
        self_test()
        return 0
    if len(argv) < 3 or argv[0].startswith("-"):
        print(__doc__, file=sys.stderr)
        return 2
    failures = convert(argv[0], argv[1], argv[2:])
    for failure in failures:
        print(f"error: {failure}", file=sys.stderr)
    if failures:
        return 1
    print(f"wrote {len(argv) - 2} icon(s) to {argv[1]}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
