"""Verify the pinned arm64 runtimes and the runtime download metadata in the APK, and that no skill runtime is bundled."""
import argparse
import struct
import zipfile
from pathlib import Path

RUNTIME_LIBRARIES = ("libproot.so", "libproot_loader.so", "libuserland_supervisor.so")
PAGE_SIZE = 16 * 1024


def check_elf(name, binary):
    if binary[:6] != b"\x7fELF\x02\x01":
        raise ValueError(f"{name} is not a little-endian ELF64 file")
    elf_type, architecture = struct.unpack_from("<HH", binary, 16)
    expected_type = 2 if name == "libproot_loader.so" else 3
    if elf_type != expected_type or architecture != 183:
        raise ValueError(f"{name} has an unexpected AArch64 ELF type")
    program_offset = struct.unpack_from("<Q", binary, 32)[0]
    entry_size, entry_count = struct.unpack_from("<HH", binary, 54)
    if entry_size != 56:
        raise ValueError(f"{name} has an unexpected ELF64 program header size")
    segments = [
        struct.unpack_from("<IIQQQQQQ", binary, program_offset + index * entry_size)
        for index in range(entry_count)
    ]
    load_count = 0
    for kind, flags, offset, address, _, _, _, alignment in segments:
        if kind != 1:
            continue
        load_count += 1
        if alignment < PAGE_SIZE or (offset - address) % PAGE_SIZE != 0:
            raise ValueError(f"{name} has a LOAD segment that is not 16 KiB aligned")
        if flags & 3 == 3:
            raise ValueError(f"{name} has a LOAD segment that is writable and executable")
    if not load_count:
        raise ValueError(f"{name} has no LOAD segments")
    print(f"{name}: {load_count} aligned LOAD segments")


def check_no_skill_runtime(apk):
    # Skills run through PRoot (AD-14, AD-21); the isolated skill runtime and its assets are gone.
    bundled = [
        name for name in apk.namelist()
        if (name.startswith("lib/") and name.rsplit("/", 1)[-1].startswith("libskill_"))
        or name.startswith("assets/skill-runtime/")
    ]
    if bundled:
        raise ValueError(f"The APK still bundles the retired skill runtime: {bundled}")
    print("Skill runtime: none bundled")


def check_runtime_downloads(apk):
    names = apk.namelist()
    if any(name.startswith("assets/lumynoid-rootfs-") for name in names):
        raise ValueError("The production APK includes a downloadable runtime archive")
    if any(name.endswith(".fixture") for name in names):
        raise ValueError("The production APK includes a test fixture")
    if "assets/lumynoid-userland.properties" in names:
        raise ValueError("The production APK still carries the retired rootfs metadata")
    # The app bundles no packages or language runtime for coding work (AD-28); the skill runtime is checked separately.
    retired = [
        name for name in names
        if name == "assets/lumynoid-userland-node.properties"
        or name.startswith("assets/coding/")
        or (name.startswith("assets/") and any(part.startswith("node-v") for part in name.split("/")[1:]))
    ]
    if retired:
        raise ValueError(f"The production APK still bundles the retired Node runtime or coding package: {retired}")
    # The release publishes the Debian rootfs itself.
    assets = Path(__file__).resolve().parents[2] / "userland/src/main/assets"
    name = "lumynoid-userland-glibc.properties"
    if apk.read(f"assets/{name}") != (assets / name).read_bytes():
        raise ValueError(f"APK runtime metadata differs from source: {name}")
    print("Runtime metadata: the Debian rootfs pin matches the source; no archive, Node pin or coding package is bundled")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    args = parser.parse_args()
    with zipfile.ZipFile(args.apk) as apk:
        for name in RUNTIME_LIBRARIES:
            entry = apk.getinfo(f"lib/arm64-v8a/{name}")
            if entry.compress_type != zipfile.ZIP_DEFLATED:
                raise ValueError(f"{name} must be packaged for extraction")
            check_elf(name, apk.read(entry))
        check_no_skill_runtime(apk)
        check_runtime_downloads(apk)


if __name__ == "__main__":
    main()
