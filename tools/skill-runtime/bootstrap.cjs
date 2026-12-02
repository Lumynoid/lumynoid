// SPDX-License-Identifier: Apache-2.0
'use strict';

const { createHash } = require('node:crypto');
const fs = require('node:fs');
const fsPromises = require('node:fs/promises');
const Module = require('node:module');
const path = require('node:path');
const { fileURLToPath, pathToFileURL } = require('node:url');
const { gunzipSync } = require('node:zlib');

// Capture the actual fd operations before installing the virtual fs API.
const { closeSync, readFileSync, readSync, writeSync } = fs;
const brokerRequestFd = 6;
const brokerReplyFd = 7;
const maxFrameBytes = 64 * 1024;
const root = '/lumynoid-offline';
const work = root + '/work';
const npmRoot = root + '/npm';
const workManifest = work + '/package.json';
const localArchive = 'file:skill.tgz';
const utf8 = new TextDecoder('utf-8', { fatal: true });
const operations = new Set(['get', 'wss-open', 'wss-send', 'wss-receive', 'wss-close', 'operation']);

function bridge(input) {
    const reply = Buffer.alloc(maxFrameBytes);
    let active = false;
    return Object.freeze({
        request(request) {
            if (active) throw new Error('broker already has an in-flight request');
            active = true;
            try {
                if (!operations.has(request?.op)) throw new Error('unsupported broker request');
                const line = JSON.stringify(request);
                if (typeof line !== 'string' || Buffer.byteLength(line) >= maxFrameBytes) {
                    throw new Error('broker request exceeds the frame limit');
                }
                const bytes = Buffer.from(line + '\n');
                for (let offset = 0; offset < bytes.length;) {
                    const count = writeSync(brokerRequestFd, bytes, offset, bytes.length - offset);
                    if (count === 0) throw new Error('broker pipe write stalled');
                    offset += count;
                }
                for (let offset = 0; offset < reply.length;) {
                    const count = readSync(brokerReplyFd, reply, offset, reply.length - offset, null);
                    if (count === 0) throw new Error('broker pipe closed');
                    const end = offset + count;
                    const newline = reply.subarray(offset, end).indexOf(10);
                    if (newline >= 0) {
                        if (newline !== count - 1) throw new Error('invalid broker reply frame');
                        const response = JSON.parse(utf8.decode(reply.subarray(0, end - 1)));
                        if (typeof response?.ok !== 'boolean') throw new Error('invalid broker reply');
                        return response;
                    }
                    offset = end;
                }
                throw new Error('broker reply exceeds the frame limit');
            } finally {
                active = false;
            }
        },
        readInput() {
            return input === null ? null : Buffer.from(input);
        },
    });
}

function wireVirtualFs(virtual) {
    virtual.realpath.native = virtual.realpath;
    virtual.realpathSync.native = virtual.realpathSync;
    for (const key of Object.keys(fs)) {
        if (typeof fs[key] === 'function' && typeof virtual[key] === 'function') fs[key] = virtual[key];
    }
    for (const key of Object.keys(fsPromises)) {
        if (typeof virtual.promises[key] === 'function') fsPromises[key] = virtual.promises[key].bind(virtual.promises);
    }
    Module.syncBuiltinESMExports();
}

function registerVirtualModules(virtual, ResolverFactory) {
    const virtualPrefix = pathToFileURL(root + '/').href;
    const resolvers = new Map();
    function resolver(conditions) {
        const key = conditions.join(',');
        if (!resolvers.has(key)) {
            resolvers.set(key, ResolverFactory.createResolver({
                fileSystem: virtual,
                useSyncFileSystemCalls: true,
                conditionNames: [...conditions, 'default'],
                extensions: ['.js', '.json', '.cjs', '.mjs'],
                mainFields: ['main'],
            }));
        }
        return resolvers.get(key);
    }

    function format(filename) {
        switch (path.extname(filename)) {
            case '.json': return 'json';
            case '.mjs': return 'module';
            case '.cjs': return 'commonjs';
        }
        for (let directory = path.dirname(filename); directory.startsWith(root + '/'); directory = path.dirname(directory)) {
            if (path.basename(directory) === 'node_modules') break;
            const manifest = path.join(directory, 'package.json');
            if (virtual.existsSync(manifest)) {
                return JSON.parse(virtual.readFileSync(manifest, 'utf8')).type === 'module' ? 'module' : 'commonjs';
            }
        }
        return 'commonjs';
    }

    Module.registerHooks({
        resolve(specifier, context, nextResolve) {
            if (Module.isBuiltin(specifier)) return nextResolve(specifier, context);
            const fromVirtual = context.parentURL?.startsWith(virtualPrefix);
            if (!fromVirtual && !specifier.startsWith(root + '/') && !specifier.startsWith(virtualPrefix)) {
                return nextResolve(specifier, context);
            }
            const parent = fromVirtual ? path.dirname(fileURLToPath(context.parentURL)) : work;
            const request = specifier.startsWith('file:') ? fileURLToPath(specifier) : specifier;
            const filename = resolver(context.conditions).resolveSync({}, parent, request);
            if (!filename?.startsWith(root + '/')) throw new Error('module is outside the virtual workspace');
            return { url: pathToFileURL(filename).href, shortCircuit: true };
        },
        load(url, context, nextLoad) {
            if (!url.startsWith(virtualPrefix)) return nextLoad(url, context);
            const filename = fileURLToPath(url);
            return { format: format(filename), source: virtual.readFileSync(filename, 'utf8'), shortCircuit: true };
        },
    });
    return format;
}

function readAndClose(fd) {
    try {
        return readFileSync(fd);
    } finally {
        closeSync(fd);
    }
}

async function installOffline(packageName, entrypoint) {
    const tree = JSON.parse(gunzipSync(readAndClose(4), { maxOutputLength: 48 * 1024 * 1024 }));
    const tools = { exports: {} };
    new Function('require', 'module', 'exports', tree.tools)(require, tools, tools.exports);
    const { createFsFromVolume, Volume, ResolverFactory } = tools.exports;
    const virtual = createFsFromVolume(new Volume());
    for (const [name, bytes] of Object.entries(tree.files)) {
        const filename = npmRoot + '/' + name;
        virtual.mkdirSync(path.dirname(filename), { recursive: true });
        virtual.writeFileSync(filename, Buffer.from(bytes, 'base64'));
    }
    const archive = readAndClose(5);
    const integrity = 'sha512-' + createHash('sha512').update(archive).digest('base64');
    virtual.mkdirSync(work + '/tmp', { recursive: true });
    virtual.writeFileSync(workManifest, '{"name":"lumynoid-skill-runtime","version":"1.0.0","private":true}');
    virtual.writeFileSync(work + '/skill.tgz', archive);
    process.cwd = () => work;
    process.env.HOME = work;
    process.env.TMPDIR = work + '/tmp';
    // Resolve Node's lazy stdin with the real filesystem before swapping its exports.
    void process.stdin;
    wireVirtualFs(virtual);
    const format = registerVirtualModules(virtual, ResolverFactory);

    const requireVirtual = Module.createRequire(workManifest);
    const Npm = requireVirtual(npmRoot + '/lib/npm.js');
    process.argv = [process.execPath, npmRoot + '/bin/npm-cli.js', 'install', localArchive,
        '--offline', '--ignore-scripts', '--no-audit', '--no-fund', '--no-bin-links',
        '--logs-max=0', '--loglevel=silent', '--cache=' + work + '/cache',
        '--userconfig=' + work + '/user.npmrc', '--globalconfig=' + work + '/global.npmrc'];
    const npm = new Npm();
    try {
        const selection = await npm.load();
        if (selection.command !== 'install') throw new Error('unexpected npm command');
        await npm.exec(selection.command);
    } finally {
        npm.unload();
    }

    const key = 'node_modules/' + packageName;
    const lock = JSON.parse(virtual.readFileSync(work + '/package-lock.json', 'utf8')).packages[key];
    const packagePath = work + '/' + key;
    const installed = JSON.parse(virtual.readFileSync(packagePath + '/package.json', 'utf8'));
    const filename = path.resolve(packagePath, entrypoint);
    if (npm.version !== '11.6.4' || installed.name !== packageName || lock?.version !== installed.version ||
        lock?.resolved !== localArchive || lock?.integrity !== integrity ||
        !filename.startsWith(packagePath + '/') || !virtual.lstatSync(filename).isFile()) {
        throw new Error('offline npm installation does not match the approved package');
    }
    return { filename, format: format(filename) };
}

async function main() {
    const { mode, packageName, entrypoint, args, hasInput } = JSON.parse(process.argv[1]);
    if (!['install', 'run'].includes(mode) || typeof packageName !== 'string' ||
        !/^(?:@[a-z0-9._~-]+\/)?[a-z0-9~-][a-z0-9._~-]*$/.test(packageName) ||
        typeof entrypoint !== 'string' || !/\.(?:js|cjs|mjs)$/.test(entrypoint) || path.isAbsolute(entrypoint) ||
        !Array.isArray(args) || args.some(arg => typeof arg !== 'string') || typeof hasInput !== 'boolean') {
        throw new Error('invalid skill launch specification');
    }
    // Read the real descriptor before npm swaps fs bindings; only the snapshot remains during execution.
    let input = null;
    if (hasInput) input = readAndClose(3);
    else closeSync(3);
    if (mode === 'install') {
        closeSync(brokerRequestFd);
        closeSync(brokerReplyFd);
    }
    const entry = await installOffline(packageName, entrypoint);
    if (mode === 'install') return;

    Object.defineProperty(globalThis, 'lumynoid', { value: bridge(input) });
    process.argv = [process.execPath, entrypoint, ...args];
    if (entry.format === 'module') await import(pathToFileURL(entry.filename).href);
    else Module._load(entry.filename, module, true);
}

main().catch(error => {
    writeSync(2, Buffer.from(`${error.stack || error}\n`).subarray(0, 4096));
    process.exitCode = 1;
});
