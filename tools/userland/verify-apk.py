"""Verify the pinned arm64 runtimes, skill assets, and the runtime download metadata in the APK."""
import argparse
import gzip
import hashlib
import struct
import zipfile
from pathlib import Path

RUNTIME_LIBRARIES = ("libproot.so", "libproot_loader.so", "libuserland_supervisor.so")
PAGE_SIZE = 16 * 1024
SKILL_TOOLS = Path(__file__).resolve().parents[1] / "skill-runtime"
SKILL_ENTRY_LIBRARIES = ("libskill_node.so", "libskill_guard.so", "libskill_launcher.so")
SKILL_LICENSES = (
    "c-ares", "libcxx", "libicu", "nodejs-lts", "openssl", "zlib", "lumynoid", "npm",
)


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
    return segments


def check_skill_elf(name, binary, libraries):
    segments = check_elf(name, binary)
    stacks = [flags for kind, flags, *_ in segments if kind == 0x6474E551]
    if len(stacks) != 1 or stacks[0] & 1 or not any(kind == 0x6474E552 for kind, *_ in segments):
        raise ValueError(f"{name} must have a non-executable stack and GNU_RELRO")
    interpreters = [binary[offset:offset + size] for kind, _, offset, _, _, size, *_ in segments if kind == 3]
    executable = name == "libskill_node.so"
    if interpreters != ([b"/system/bin/linker64\0"] if executable else []):
        raise ValueError(f"{name} has an unexpected ELF interpreter")

    [(dynamic_offset, dynamic_size)] = [(offset, size) for kind, _, offset, _, _, size, *_ in segments if kind == 2]
    tags = {}
    for tag, value in struct.iter_unpack("<QQ", binary[dynamic_offset:dynamic_offset + dynamic_size]):
        if tag == 0:
            break
        tags.setdefault(tag, []).append(value)
    if (24 not in tags and not (tags.get(30, [0])[0] & 8 or tags.get(0x6FFFFFFB, [0])[0] & 1)
            or 22 in tags or tags.get(30, [0])[0] & 4):
        raise ValueError(f"{name} must bind now and have no text relocations")

    [string_address] = tags[5]
    [string_size] = tags[10]
    [string_offset] = [
        offset + string_address - address
        for kind, _, offset, address, _, size, *_ in segments
        if kind == 1 and address <= string_address and string_address + string_size <= address + size
    ]
    table = binary[string_offset:string_offset + string_size]

    def strings(tag):
        return [table[index:table.index(b"\0", index)].decode("ascii") for index in tags.get(tag, ())]

    needed = set(strings(1))
    if (needed - libraries - {"libc.so", "libm.so", "libdl.so"}
            or "libskill_launcher.so" in needed
            or ("libskill_guard.so" in needed) != executable):
        raise ValueError(f"{name} has an unexpected runtime dependency: {sorted(needed)}")
    if not executable and strings(14) != [name]:
        raise ValueError(f"{name} has an unexpected SONAME")
    bundled = executable or name not in SKILL_ENTRY_LIBRARIES
    if strings(15) or strings(29) != (["$ORIGIN"] if bundled else []):
        raise ValueError(f"{name} has an unexpected library search path")


def check_skill_runtime(apk, jni_directory):
    dependencies = {
        line.split("\t")[1] for line in (SKILL_TOOLS / "runtime-libs.tsv").read_text().splitlines()
    }
    libraries = dependencies.union(SKILL_ENTRY_LIBRARIES)
    expected_paths = {f"lib/arm64-v8a/{name}" for name in libraries}
    runtime_paths = [
        name for name in apk.namelist()
        if name.startswith("lib/") and name.rsplit("/", 1)[-1].startswith("libskill_")
    ]
    if len(runtime_paths) != len(expected_paths) or set(runtime_paths) != expected_paths:
        raise ValueError("APK skill runtime libraries do not match the pinned arm64 set")
    for name in sorted(libraries):
        entry = apk.getinfo(f"lib/arm64-v8a/{name}")
        if entry.compress_type != zipfile.ZIP_DEFLATED:
            raise ValueError(f"{name} must be packaged for extraction")
        binary = apk.read(entry)
        with (jni_directory / name).open("rb") as generated:
            expected_digest = hashlib.file_digest(generated, "sha256").digest()
        if hashlib.sha256(binary).digest() != expected_digest:
            raise ValueError(f"APK {name} differs from the generated skill runtime binary")
        check_skill_elf(name, binary, libraries)

    prefix = "assets/skill-runtime/"
    digests = dict(
        (name, digest) for digest, name in (
            line.split() for line in apk.read(prefix + "asset-digests.sha256").decode("ascii").splitlines()
        )
    )
    if set(digests) != {"bootstrap.cjs", "npm-tree.bin"}:
        raise ValueError("APK skill asset digest inventory is incomplete")
    for name, digest in digests.items():
        with apk.open(prefix + name) as member:
            if hashlib.file_digest(member, "sha256").hexdigest() != digest:
                raise ValueError(f"APK skill asset digest mismatch: {name}")
    if apk.read(prefix + "bootstrap.cjs") != (SKILL_TOOLS / "bootstrap.cjs").read_bytes():
        raise ValueError("APK skill bootstrap differs from the approved source")

    canonical = hashlib.sha256()
    size = 0
    with apk.open(prefix + "npm-tree.bin") as stream, gzip.GzipFile(fileobj=stream) as npm:
        while chunk := npm.read(64 * 1024):
            size += len(chunk)
            if size > 48 * 1024 * 1024:
                raise ValueError("APK skill npm tree exceeds the bootstrap limit")
            canonical.update(chunk)
    if canonical.hexdigest() != (SKILL_TOOLS / "npm-tree.sha256").read_text().strip():
        raise ValueError("APK npm tree differs from the pinned build input")
    for name in ("runtime-inputs.tsv", "native-sources.tsv", "npm-bundler-lock.json"):
        if apk.read(prefix + "notices/" + name) != (SKILL_TOOLS / name).read_bytes():
            raise ValueError(f"APK skill notices differ from source: {name}")
    for name in (*[f"{package}-LICENSE.txt" for package in SKILL_LICENSES], "npm-vfs-licenses.txt"):
        if apk.getinfo(prefix + "notices/" + name).file_size == 0:
            raise ValueError(f"APK has an empty skill runtime notice: {name}")
    print("Skill runtime: generated ELF bytes, pinned bootstrap, npm tree, and notices verified")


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
    parser.add_argument(
        "--skill-jni-dir", type=Path, required=True,
        help="trusted arm64-v8a output directory from :userland:buildSkillRuntime",
    )
    args = parser.parse_args()
    with zipfile.ZipFile(args.apk) as apk:
        for name in RUNTIME_LIBRARIES:
            entry = apk.getinfo(f"lib/arm64-v8a/{name}")
            if entry.compress_type != zipfile.ZIP_DEFLATED:
                raise ValueError(f"{name} must be packaged for extraction")
            check_elf(name, apk.read(entry))
        check_skill_runtime(apk, args.skill_jni_dir)
        check_runtime_downloads(apk)


if __name__ == "__main__":
    main()
