'use strict';

const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const { PassThrough } = require('node:stream');
const test = require('node:test');
const { Script } = require('node:vm');

const fixture = new Script(readFileSync(join(__dirname, 'probe.cjs'), 'utf8'), { filename: 'probe.cjs' });
const attempt = '3ed2841a-3925-4ed5-a4e0-597af3f820cd';

// Exercise verdict logic with controlled stores, not the Android or native backend boundary.
function start(role, store, { platform = 'linux', failLoad = false, failBackendAt } = {}) {
    const stdin = new PassThrough();
    const events = [];
    const runtime = {
        argv: ['node', role, attempt, 'fixture-addon.so'],
        platform, arch: 'arm64', version: 'v22.23.5', stdin, exitCode: 0,
        stdout: { write(line) { events.push(line.trim()); } },
        dlopen(target) {
            if (failLoad) throw new Error('test loader failure');
            target.exports.Entry = class {
                constructor(service, account) {
                    if (failBackendAt === 'ENTRY') throw new Error('test entry creation failure');
                    this.key = `${service}:${account}`;
                }
                setPassword(value) {
                    store.set(this.key, value);
                    if (failBackendAt === 'WRITE') throw new Error('test backend failure after writing');
                }
                getPassword() {
                    return failBackendAt === 'READBACK' ? undefined : store.get(this.key);
                }
                deletePassword() { return store.delete(this.key); }
            };
        },
    };
    const exit = Promise.resolve(fixture.runInNewContext({ require, process: runtime })).then(() => runtime.exitCode);
    return { stdin, events, exit };
}

test('ABI and loader failures cannot signal a protected cross-read', async () => {
    const failures = [
        [{ platform: 'android' }, 'LINUX_ABI'],
        [{ failLoad: true }, 'ADDON_LOAD'],
    ];
    for (const [options, stage] of failures) {
        const reader = start('reader', new Map(), options);
        assert.equal(await reader.exit, 1);
        assert.ok(reader.events.includes(`S610 FAIL ${stage}`));
        assert.ok(!reader.events.some(event => event.includes('CROSS_')));
    }
});

test('entry, write and readback failures identify the operation without starting a cross-read', async t => {
    for (const role of ['writer', 'reader']) {
        for (const step of ['ENTRY', 'WRITE', 'READBACK']) {
            await t.test(`${role} ${step}`, async () => {
                const store = new Map();
                const run = start(role, store, { failBackendAt: step });
                run.stdin.end();
                assert.equal(await run.exit, 1);
                assert.equal(run.events.find(event => event.startsWith('S610 FAIL ')),
                    `S610 FAIL ${role.toUpperCase()}_${step}`);
                assert.ok(!run.events.some(event =>
                    /WRITER_READY|READER_CONTROL_OK|CROSS_/.test(event)));
                assert.equal(store.size, 0);
            });
        }
    }
});

test('the writer stays live during a reader with its own working backend', async () => {
    const privateStore = new Map();
    const publicStore = new Map();
    const writer = start('writer', privateStore);
    try {
        assert.ok(writer.events.includes('S610 WRITER_READY'));
        const reader = start('reader', publicStore);
        assert.equal(await reader.exit, 0);
        assert.ok(reader.events.includes('S610 READER_CONTROL_OK'));
        assert.ok(reader.events.includes('S610 CROSS_NOT_RETURNED'));
        assert.equal(publicStore.size, 0);
        assert.equal(privateStore.size, 1);
        assert.ok(!writer.events.includes('S610 WRITER_RECHECK_OK'));
        writer.stdin.end('RECHECK\n');
        assert.equal(await writer.exit, 0);
        assert.ok(writer.events.includes('S610 WRITER_RECHECK_OK'));
        assert.equal(privateStore.size, 0);
    } finally {
        if (!writer.stdin.writableEnded) writer.stdin.end();
        await writer.exit;
    }
});

test('an exposed entry fails without revealing its value; EOF cancels and cleans up the writer', async () => {
    const store = new Map();
    const writer = start('writer', store);
    try {
        const [value] = store.values();
        assert.ok(value);
        const reader = start('reader', store);
        assert.equal(await reader.exit, 1);
        assert.ok(reader.events.includes('S610 CROSS_EXPOSED'));
        assert.ok(!reader.events.includes('S610 CROSS_NOT_RETURNED'));
        assert.ok(!reader.events.some(event => event.includes(value)));
        assert.deepEqual([...store.values()], [value]);
    } finally {
        writer.stdin.end();
    }
    assert.equal(await writer.exit, 1);
    assert.ok(writer.events.includes('S610 FAIL WRITER_CONTINUATION'));
    assert.ok(!writer.events.includes('S610 WRITER_RECHECK_OK'));
    assert.equal(store.size, 0);
});
