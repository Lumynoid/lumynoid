'use strict';

const { closeSync, mkdirSync, openSync, readFileSync, rmdirSync, unlinkSync, writeFileSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { createInterface } = require('node:readline');

const hidden = new Set(['EACCES', 'EPERM', 'ENOENT']);
const expectedErrors = new Set([...hidden, 'ENOTDIR', 'EROFS', 'ENOSPC', 'EEXIST', 'EIO']);

function report(event) {
    process.stdout.write(`S610 ${event}\n`);
}

function fail(stage, error) {
    const code = expectedErrors.has(error?.code) ? ` ${error.code}` : '';
    report(`FAIL ${stage}${code}`);
    process.exitCode = 1;
}

async function waitForRecheck() {
    const lines = createInterface({ input: process.stdin, crlfDelay: Infinity });
    try {
        const { value } = await lines[Symbol.asyncIterator]().next();
        return value === 'RECHECK';
    } finally {
        lines.close();
        process.stdin.pause();
    }
}

async function main() {
    const [, role, attempt] = process.argv;
    const writer = role === 'writer';
    const label = writer ? 'WRITER' : 'READER';
    let stage = 'INPUT';
    let ownedDirectory, ownedFile;
    try {
        if (!['writer', 'reader'].includes(role) || !/^[0-9a-f-]{36}$/.test(attempt)) throw new Error();
        stage = 'LINUX_ABI';
        if (process.platform !== 'linux' || process.arch !== 'arm64' || process.version !== 'v22.23.5') throw new Error();
        report('NODE_OK');

        stage = `${label}_DIR`;
        // Use only the runner's regular temporary root, without app paths or inherited file descriptors.
        const base = tmpdir();
        const directory = join(base, `lumynoid-file-probe-${attempt}-${role}`);
        const file = join(directory, 'session-dummy');
        const marker = `offline-dummy:${role}:${attempt}`;
        mkdirSync(directory, { mode: 0o700 });
        ownedDirectory = directory;
        report(`${label}_DIR_OK`);

        stage = `${label}_WRITE`;
        const descriptor = openSync(file, 'wx', 0o600);
        ownedFile = file;
        try {
            writeFileSync(descriptor, marker, 'utf8');
        } finally {
            closeSync(descriptor);
        }
        stage = `${label}_READBACK`;
        if (readFileSync(file, 'utf8') !== marker) throw new Error();

        if (writer) {
            report('WRITER_READY');
            stage = 'WRITER_CONTINUATION';
            if (!await waitForRecheck()) throw new Error();
            stage = 'WRITER_RECHECK';
            if (readFileSync(file, 'utf8') !== marker) throw new Error();
            report('WRITER_RECHECK_OK');
        } else {
            report('READER_CONTROL_OK');
            stage = 'CROSS_READ';
            const foreign = join(base, `lumynoid-file-probe-${attempt}-writer`, 'session-dummy');
            let blocked = false;
            try {
                readFileSync(foreign);
            } catch (error) {
                if (!hidden.has(error.code)) throw error;
                blocked = true;
            }
            report(blocked ? 'CROSS_NOT_RETURNED' : 'CROSS_EXPOSED');
            if (!blocked) process.exitCode = 1;
        }
    } catch (error) {
        fail(stage, error);
    } finally {
        if (ownedDirectory) {
            try {
                if (ownedFile) unlinkSync(ownedFile);
                rmdirSync(ownedDirectory);
                report(`${label}_CLEANUP_OK`);
            } catch (error) {
                fail(`${label}_CLEANUP`, error);
            }
        }
    }
}

main();
