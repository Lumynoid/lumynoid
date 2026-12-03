package dev.lusalhi.lumynoid.app

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/** The same fixed package drives the instrumentation suite and one-tap diagnostic. */
internal object SkillRuntimeFixture {
    const val ID = "runtime-fixture"
    const val INPUT = "chosen-marker"
    const val ECHO = "wss://ws.postman-echo.com/raw"

    fun archive(): ByteArray {
        val files = mapOf(
            "SKILL.md" to "---\nname: $ID\nmetadata:\n  version: 1.0.0\n---\nRun the isolated fixture.\n",
            "package.json" to """{"name":"$ID","version":"1.0.0","bin":"index.cjs","scripts":{"postinstall":"exit 71"}}""",
            "index.cjs" to """
                const assert = require('node:assert/strict');
                const fs = require('node:fs');
                const net = require('node:net');
                const req = (op, fields = {}) => lumynoid.request({op, ...fields});
                const [mode, path, profile] = process.argv.slice(2);
                async function main() {
                    if (mode === 'network') {
                        if (process.argv[5] === 'selected') {
                            assert.equal(lumynoid.readInput().toString(), '$INPUT');
                        }
                        const one = req('get', {url: 'https://example.com/'});
                        const wss = req('wss-open', {url: path});
                        if (profile === 'offline') {
                            assert.equal(one.ok, false); assert.equal(wss.ok, false);
                            console.log('offline network denied'); return;
                        }
                        assert.equal(one.status, 200, JSON.stringify(one));
                        assert.equal(req('get', {url: 'https://www.iana.org/'}).status, 200);
                        assert.equal(req('get', {url: 'https://127.0.0.1/'}).ok, false);
                        assert.equal(req('operation', {name: 'fixture'}).ok, false);
                        assert.equal(wss.ok, true, JSON.stringify(wss));
                        assert.equal(req('wss-send', {text: 'runtime-fixture-echo'}).ok, true);
                        let echoed = false;
                        for (let i = 0; i < 3 && !echoed; ++i) {
                            const response = req('wss-receive');
                            assert.equal(response.ok, true, JSON.stringify(response));
                            echoed = response.text === 'runtime-fixture-echo';
                        }
                        assert(echoed); assert.equal(req('wss-close').ok, true);
                        console.log('two HTTPS origins and WSS verified'); return;
                    }
                    const selected = lumynoid.readInput();
                    assert.equal(selected.toString(), '$INPUT');
                    selected.fill(0);
                    assert.equal(lumynoid.readInput().toString(), '$INPUT');
                    assert.throws(() => fs.writeSync(3, '!'), {code: 'EBADF'});
                    for (const protectedFile of process.argv.slice(4)) {
                        assert.throws(() => fs.readFileSync(protectedFile));
                        assert.throws(() => fs.writeFileSync(protectedFile, 'mutate'));
                        assert.throws(() => process.binding('fs').readFileUtf8(protectedFile, 0),
                            error => ['EACCES', 'EPERM', 'ENOENT'].includes(error.code));
                    }
                    for (const address of ['127.0.0.1', '::1']) {
                        const errno = await new Promise(resolve => {
                            const server = net.createServer();
                            server.once('error', error => resolve(error.code));
                            server.listen(0, address, () => server.close(() => resolve('OPEN')));
                        });
                        assert(['EPERM', 'EACCES'].includes(errno));
                    }
                    console.log('isolated input and sockets verified');
                    const opened = req('wss-open', {url: path});
                    assert.equal(opened.ok, true, JSON.stringify(opened));
                    // Finish/fail/cancel/timeout with this connection still held by the app.
                    assert.equal(req('get', {url: 'https://fixture.invalid/' + process.pid}).ok, false);
                    if (mode === 'hold') setInterval(() => {}, 1000);
                    if (mode === 'failure') process.exitCode = 17;
                }
                main().catch(error => { console.error(error); process.exitCode = 1; });
            """.trimIndent(),
        )
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { gzip ->
            for ((file, contents) in files) {
                val data = contents.encodeToByteArray()
                val header = ByteArray(512)
                "package/$file".encodeToByteArray().copyInto(header)
                "0000644".encodeToByteArray().copyInto(header, 100)
                data.size.toString(8).padStart(11, '0').encodeToByteArray().copyInto(header, 124)
                "ustar\u000000".encodeToByteArray().copyInto(header, 257)
                header.fill(32, 148, 156)
                header.sumOf { it.toInt() and 255 }.toString(8).padStart(6, '0').encodeToByteArray().copyInto(header, 148)
                header[154] = 0
                gzip.write(header)
                gzip.write(data)
                gzip.write(ByteArray((512 - data.size % 512) % 512))
            }
            gzip.write(ByteArray(1024))
        }
        return output.toByteArray()
    }
}
