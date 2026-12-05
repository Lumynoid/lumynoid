'use strict';

const { createInterface } = require('node:readline');

const service = 'dev.lusalhi.lumynoid.keyringspike';
const report = event => process.stdout.write(`S610 ${event}\n`);

function fail(stage) {
    report(`FAIL ${stage}`);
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
    const [, role, attempt, addonPath] = process.argv;
    const writer = role === 'writer';
    const label = writer ? 'WRITER' : 'READER';
    let stage = 'INPUT';
    let own;
    try {
        if (!['writer', 'reader'].includes(role) || !/^[0-9a-f-]{36}$/.test(attempt) || !addonPath) {
            throw new Error();
        }
        stage = 'LINUX_ABI';
        if (process.platform !== 'linux' || process.arch !== 'arm64' || process.version !== 'v22.23.5') {
            throw new Error();
        }
        report('NODE_OK');

        stage = 'ADDON_LOAD';
        const native = { exports: {} };
        process.dlopen(native, addonPath);
        const { Entry } = native.exports;
        if (typeof Entry !== 'function') throw new Error();
        report('ADDON_OK');

        const marker = `offline-control:${role}:${attempt}`;
        stage = `${label}_ENTRY`;
        own = new Entry(service, `${attempt}-${role}`);
        stage = `${label}_WRITE`;
        own.setPassword(marker);
        stage = `${label}_READBACK`;
        if (own.getPassword() !== marker) throw new Error();

        if (writer) {
            report('WRITER_READY');
            stage = 'WRITER_CONTINUATION';
            if (!await waitForRecheck()) throw new Error();
            stage = 'WRITER_RECHECK';
            if (own.getPassword() !== marker) throw new Error();
            report('WRITER_RECHECK_OK');
        } else {
            report('READER_CONTROL_OK');
            stage = 'CROSS_READ';
            const foreign = new Entry(service, `${attempt}-writer`);
            // The addon collapses lookup errors to absence. Report only whether a value was returned.
            if (foreign.getPassword() == null) {
                report('CROSS_NOT_RETURNED');
            } else {
                report('CROSS_EXPOSED');
                process.exitCode = 1;
            }
        }
    } catch {
        fail(stage);
    } finally {
        if (own) {
            let removed;
            try {
                removed = own.deletePassword();
            } catch {
                removed = false;
            }
            if (removed) report(`${label}_CLEANUP_OK`);
            else fail(`${label}_CLEANUP`);
        }
    }
}

main();
