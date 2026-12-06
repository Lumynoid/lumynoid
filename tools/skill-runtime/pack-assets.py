# SPDX-License-Identifier: Apache-2.0
"""Bundle the locked npm distribution and VFS tooling without running npm lifecycle scripts."""
import base64
import concurrent.futures
import gzip
import hashlib
import json
import platform
import shutil
import subprocess
import sys
import tarfile
from pathlib import Path, PurePosixPath


TOOL_DIR = Path(__file__).resolve().parent
LOCK_NAME = 'npm-bundler-lock.json'


def unpack_package(archive, destination):
    with tarfile.open(archive, 'r:gz') as source:
        for item in source:
            path = PurePosixPath(item.name)
            if path.parts[0] != 'package' or '..' in path.parts or not (item.isdir() or item.isfile()):
                raise ValueError(f'Unexpected tar entry {item.name} in {archive.name}')
            output = destination.joinpath(*path.parts[1:])
            if item.isdir():
                output.mkdir(parents=True, exist_ok=True)
            else:
                output.parent.mkdir(parents=True, exist_ok=True)
                with source.extractfile(item) as member, output.open('xb') as target:
                    shutil.copyfileobj(member, target)


def fetch_bundler_packages(work):
    arches = {'aarch64': 'arm64', 'arm64': 'arm64', 'x86_64': 'x64'}
    operating_system = platform.system().lower()
    tool = f'node_modules/@esbuild/{operating_system}-{arches[platform.machine()]}'
    packages = json.loads((TOOL_DIR / LOCK_NAME).read_text())['packages']
    if tool not in packages:
        raise ValueError(f'No pinned esbuild binary for {operating_system}/{platform.machine()}')
    bundle = work / 'bundler'
    selected = [(name, entry) for name, entry in packages.items()
                if name and (not name.startswith('node_modules/@esbuild/') or name == tool)]

    def fetch(selection):
        index, (name, entry) = selection
        archive = work / f'bundler-{index}.tgz'
        url = entry['resolved']
        if not url.startswith('https://registry.npmjs.org/'):
            raise ValueError(f'Unexpected bundler package source: {url}')
        subprocess.run(['curl', '-fsSL', '--proto', '=https', '--retry', '3', '--max-time', '120',
                        url, '-o', archive], check=True)
        with archive.open('rb') as stream:
            digest = base64.b64encode(hashlib.file_digest(stream, 'sha512').digest()).decode('ascii')
        if entry['integrity'] != 'sha512-' + digest:
            raise ValueError(f'Bundler package digest mismatch: {name}')
        return name, archive

    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as executor:
        for name, archive in executor.map(fetch, enumerate(selected)):
            unpack_package(archive, bundle / name)
    binary = bundle / tool / 'bin/esbuild'
    binary.chmod(0o755)
    return bundle, binary


def write_notices(npm, bundle, output):
    shutil.copyfile(npm / 'LICENSE', output / 'npm-LICENSE.txt')
    with (output / 'npm-vfs-licenses.txt').open('wb') as notices:
        for license_file in sorted(bundle.rglob('*')):
            if license_file.is_file() and license_file.name.lower().startswith(('license', 'licence', 'notice', 'copying', 'copyright')):
                notices.write(f'\n--- {license_file.relative_to(bundle).as_posix()} ---\n'.encode('utf-8'))
                notices.write(license_file.read_bytes())
                notices.write(b'\n')


def main():
    work, npm_archive, assets = map(Path, sys.argv[1:])
    npm = work / 'npm'
    unpack_package(npm_archive, npm)
    if json.loads((npm / 'package.json').read_text())['version'] != '11.6.4':
        raise ValueError('Unexpected npm distribution version')
    bundle, binary = fetch_bundler_packages(work)
    with (TOOL_DIR / 'vfs-tools.cjs').open('rb') as entry:
        tools = subprocess.check_output([
            binary, '--bundle', '--platform=node', '--target=node24', '--format=cjs', '--legal-comments=inline',
        ], cwd=bundle, stdin=entry).decode('utf-8')
    files = {file.relative_to(npm).as_posix(): base64.b64encode(file.read_bytes()).decode('ascii')
             for file in sorted(npm.rglob('*'), key=Path.as_posix) if file.is_file()}
    payload = json.dumps({'tools': tools, 'files': files}, separators=(',', ':')).encode('utf-8')
    if hashlib.sha256(payload).hexdigest() != (TOOL_DIR / 'npm-tree.sha256').read_text().strip():
        raise ValueError('Canonical npm tree differs from the pinned digest')
    # AAPT expands assets with a .gz extension and removes the suffix.
    with (assets / 'npm-tree.bin').open('wb') as target:
        with gzip.GzipFile(filename='', fileobj=target, mode='wb', mtime=0) as packed:
            packed.write(payload)
    write_notices(npm, bundle, assets / 'notices')


if __name__ == '__main__':
    main()
