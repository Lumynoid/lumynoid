"""Stage only the pinned offline probe's ELF payload and record its provenance."""

import argparse
import base64
from contextlib import ExitStack
import hashlib
import json
import os
from pathlib import Path
import posixpath
import re
import shutil
import struct
import subprocess
import tarfile


ADDON_URL = (
    "https://registry.npmjs.org/@napi-rs/keyring-linux-arm64-musl/-/"
    "keyring-linux-arm64-musl-1.2.0.tgz"
)
ADDON_INTEGRITY = (
    "sha512-8TDymrpC4P1a9iDEaegT7RnrkmrJN5eNZh3Im3UEV5PPYGtrb82CRxsuFohthCWQW81O483u1bu+25+XA4nKUw=="
)
ADDON_MEMBER = "package/keyring.linux-arm64-musl.node"
MUSL_MEMBER = "lib/ld-musl-aarch64.so.1"
MUSL_LIBC = "libc.musl-aarch64.so.1"
NATIVE_LIBS = ("libproot.so", "libproot_loader.so")


def verify_digest(binary, algorithm, expected, label, *, sri=False):
    digest = hashlib.file_digest(binary, algorithm)
    actual = f"{algorithm}-" + base64.b64encode(digest.digest()).decode("ascii") if sri else digest.hexdigest()
    if actual != expected:
        raise ValueError(f"{label} does not match pinned integrity")
    binary.seek(0)


def archive_member(index, path):
    """Resolve archive links only within the authenticated archive namespace."""
    visited = set()
    while path not in visited:
        visited.add(path)
        member = index.get(path)
        if member is None:
            raise ValueError(f"Missing archive member: {path}")
        if member.isfile():
            return member
        if not (member.issym() or member.islnk()):
            raise ValueError(f"Not a regular archive file or link: {path}")
        target = member.linkname
        if member.issym() and not target.startswith("/"):
            target = posixpath.join(posixpath.dirname(path), target)
        path = posixpath.normpath(target.lstrip("/"))
    raise ValueError(f"Archive link cycle: {path}")


def archive_index(archive):
    return {posixpath.normpath(member.name): member for member in archive}


def elf_info(path, *, shared=False):
    with path.open("rb") as binary:
        header = binary.read(20)
    if len(header) != 20 or not header.startswith(b"\x7fELF\x02\x01\x01"):
        raise ValueError(f"{path.name}: expected little-endian ELF64")
    kind, machine = struct.unpack_from("<HH", header, 16)
    if machine != 183 or kind not in ((3,) if shared else (2, 3)):
        raise ValueError(f"{path.name}: unexpected AArch64 ELF type or architecture")

    report = subprocess.check_output(
        ["readelf", "-W", "-l", "-d", str(path)], text=True, env={**os.environ, "LC_ALL": "C"}
    )
    alignments = []
    for line in report.splitlines():
        fields = line.split()
        if fields and fields[0] == "LOAD":
            offset, address = (int(value, 16) for value in fields[1:3])
            alignment = int(fields[-1], 16)
            if alignment < 4096 or alignment & (alignment - 1) or (address - offset) % alignment:
                raise ValueError(f"{path.name}: invalid ELF LOAD alignment")
            alignments.append(alignment)
    if not alignments:
        raise ValueError(f"{path.name}: no ELF LOAD segments")
    needed = re.findall(r"\(NEEDED\).*\[([^\]]+)\]", report)
    interpreter = re.search(r"\[Requesting program interpreter: ([^\]]+)\]", report)
    return needed, interpreter[1] if interpreter else None, alignments


def apk_soname(name):
    if not re.fullmatch(r"lib[A-Za-z0-9_+.-]+\.so(?:\.[0-9]+)*", name):
        raise ValueError(f"Unexpected Linux dependency basename: {name}")
    # Android extracts only lib*.so. Musl must find the exact DT_NEEDED basename on disk.
    return name if name.endswith(".so") else f"{name}.so"


def stage(work, native, rootfs, addon, provenance):
    lib_dir = work / "lib/arm64-v8a"
    assets = work / "assets"
    lib_dir.mkdir(parents=True)
    assets.mkdir()
    binaries = provenance["elfs"]
    root_index = archive_index(rootfs)
    musl = archive_member(root_index, MUSL_MEMBER)
    if archive_member(root_index, f"lib/{MUSL_LIBC}") != musl:
        raise ValueError("Pinned musl libc alias does not resolve to the interpreter")
    patchelf = os.environ.get("PATCHELF") or "patchelf"

    def record(path, source, source_sha, source_alignment, staged_alignment, aliases):
        staged_sha = source_sha
        if aliases:
            with path.open("rb") as binary:
                staged_sha = hashlib.file_digest(binary, "sha256").hexdigest()
        binaries[path.name] = {
            **source,
            "source_sha256": source_sha,
            "staged_sha256": staged_sha,
            "source_minimum_load_alignment": source_alignment,
            "staged_minimum_load_alignment": staged_alignment,
            "needed_aliases": aliases,
        }

    def stage_linux(archive, member, requested, output, source_kind, *, shared=True):
        if output in binaries or output in NATIVE_LIBS:
            raise ValueError(f"Colliding APK library basename: {output}")
        path = lib_dir / output
        with archive.extractfile(member) as binary, path.open("wb") as staged:
            shutil.copyfileobj(binary, staged)
        with path.open("rb") as binary:
            source_sha = hashlib.file_digest(binary, "sha256").hexdigest()
        needed, interpreter, alignments = elf_info(path, shared=shared)
        source_alignment = min(alignments)
        if interpreter != (f"/{MUSL_MEMBER}" if output == "libprobe_node.so" else None):
            raise ValueError(f"{output}: unexpected ELF interpreter: {interpreter}")
        deps = [name for name in needed if name not in (MUSL_LIBC, "libc.so")]
        aliases = {name: packaged for name in deps if (packaged := apk_soname(name)) != name}
        if aliases:
            if "patchelf" not in provenance:
                version = subprocess.check_output([patchelf, "--version"], text=True).strip()
                if version != "patchelf 0.18.0":
                    raise ValueError("ELF aliases require patchelf 0.18.0 (set PATCHELF if needed)")
                provenance["patchelf"] = version
            command = [patchelf, "--page-size", str(max(16384, *alignments))]
            for original, packaged in aliases.items():
                command.extend(("--replace-needed", original, packaged))
            subprocess.run([*command, str(path)], check=True)
            staged_needed, staged_interpreter, staged_alignments = elf_info(path, shared=shared)
            if (
                staged_needed != [aliases.get(name, name) for name in needed]
                or interpreter != staged_interpreter
                or min(staged_alignments) < source_alignment
            ):
                raise ValueError(f"{output}: ELF alias rewrite did not preserve the expected layout and dependencies")
            alignments = staged_alignments
        record(path, {"input": source_kind, "member": requested, "resolved_member": member.name},
               source_sha, source_alignment, min(alignments), aliases)
        return deps

    for name in NATIVE_LIBS:
        path = lib_dir / name
        shutil.copyfile(native / name, path)
        _, _, alignments = elf_info(path)
        with path.open("rb") as binary:
            source_sha = hashlib.file_digest(binary, "sha256").hexdigest()
        alignment = min(alignments)
        record(path, {"input": "caller-supplied Android JNI", "basename": name}, source_sha,
               alignment, alignment, {})

    deps = stage_linux(rootfs, musl, f"/{MUSL_MEMBER}", "libprobe_musl.so", "rootfs")
    deps += stage_linux(rootfs, archive_member(root_index, "usr/bin/node"), "./usr/bin/node",
                        "libprobe_node.so", "rootfs", shared=False)
    if addon is not None:
        deps += stage_linux(addon, archive_member(archive_index(addon), ADDON_MEMBER), ADDON_MEMBER,
                            "libprobe_keyring.so", "npm addon")
    packaged_deps = {}
    for name in deps:
        output = apk_soname(name)
        if output in packaged_deps:
            if packaged_deps[output] != name:
                raise ValueError(f"Colliding APK dependency basename: {output}")
            continue
        requested = next((f"{directory}/{name}" for directory in ("lib", "usr/lib")
                          if f"{directory}/{name}" in root_index), None)
        if requested is None:
            raise ValueError(f"Pinned rootfs does not supply DT_NEEDED library {name}")
        deps.extend(stage_linux(rootfs, archive_member(root_index, requested), requested, output, "rootfs"))
        packaged_deps[output] = name

    (assets / "probe-libs.txt").write_text("".join(f"{name}\n" for name in sorted(packaged_deps)), encoding="utf-8")
    (work / "provenance.json").write_text(json.dumps(provenance, indent=2, sort_keys=True) + "\n", encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("metadata", type=Path)
    parser.add_argument("work", type=Path)
    parser.add_argument("native", type=Path)
    parser.add_argument("rootfs", type=Path)
    parser.add_argument("addon", type=Path, nargs="?")
    parser.add_argument("--file-only", action="store_true", help="omit the native keyring addon")
    args = parser.parse_args()
    if args.file_only and args.addon is not None:
        parser.error("--file-only does not accept a keyring addon")
    try:
        metadata = dict(line.split("=", 1) for line in args.metadata.read_text(encoding="utf-8").splitlines())
        rootfs_sha = metadata.get("sha256", "")
        if not re.fullmatch(r"[0-9a-f]{64}", rootfs_sha):
            raise ValueError("missing or malformed rootfs SHA-256 in userland metadata")
        with args.rootfs.open("rb") as rootfs_file, ExitStack() as files:
            # Reject the wrong rootfs before an optional npm fetch, or any extraction.
            verify_digest(rootfs_file, "sha256", rootfs_sha, "rootfs SHA-256")
            provenance = {
                "probe_mode": "file" if args.file_only else "keyring",
                "rootfs": {"asset": metadata["asset"], "version": metadata["version"], "sha256": rootfs_sha},
                "elfs": {},
            }
            addon_archive = None
            if not args.file_only:
                addon = args.addon
                if addon is None:
                    addon = args.work / "keyring-musl.tgz"
                    subprocess.run(["curl", "-fsSL", "--proto", "=https", "--max-time", "60", "-o", str(addon),
                                    ADDON_URL], check=True)
                addon_file = files.enter_context(addon.open("rb"))
                verify_digest(addon_file, "sha512", ADDON_INTEGRITY, "keyring tarball SHA-512", sri=True)
                provenance["npm_addon"] = {"url": ADDON_URL, "integrity": ADDON_INTEGRITY}
                addon_archive = files.enter_context(tarfile.open(fileobj=addon_file, mode="r:gz"))
            with tarfile.open(fileobj=rootfs_file, mode="r:gz") as rootfs:
                stage(args.work, args.native, rootfs, addon_archive, provenance)
    except (KeyError, OSError, ValueError, tarfile.TarError, subprocess.SubprocessError) as error:
        parser.exit(1, f"ELF staging failed: {error}\n")


if __name__ == "__main__":
    main()
