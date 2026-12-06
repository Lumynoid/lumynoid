// SPDX-License-Identifier: Apache-2.0
const fs = require('node:fs');
const net = require('node:net');
const transport = require('./node-transport');
const { strict: assert } = require('node:assert');

const [id, mode, httpsBase, wssBase, localPort] = process.argv.slice(2);
const offline = mode === 'offline';

function exchange(url) {
    return new Promise((resolve, reject) => {
        const socket = new WebSocket(url);
        const timer = setTimeout(() => {
            reject(new Error('WebSocket deadline'));
            socket.close();
        }, 9000);
        socket.addEventListener('open', () => socket.send('fixture'), { once: true });
        socket.addEventListener('message', event => {
            clearTimeout(timer);
            socket.close();
            resolve(event.data);
        }, { once: true });
        socket.addEventListener('error', event => {
            clearTimeout(timer);
            reject(new Error(event.message || 'WebSocket connection failed'));
        }, { once: true });
        socket.addEventListener('close', () => {
            clearTimeout(timer);
            reject(new Error('WebSocket closed before receipt'));
        }, { once: true });
    });
}

function fetchReceipt(url) {
    return fetch(url, { redirect: 'error', signal: AbortSignal.timeout(9000) }).then(response => {
        assert.equal(response.status, 200);
        return response.text();
    });
}

async function run() {
    assert.match(id, /^[a-f0-9]{32}$/);
    assert.ok(offline || mode === 'online');
    const socket = net.createConnection({ host: '127.0.0.1', port: Number(localPort), timeout: 1000 });
    const denied = await new Promise(resolve => {
        socket.once('error', error => resolve(error.code === 'EPERM' || error.code === 'EACCES'));
        socket.once('connect', () => resolve(false));
        socket.once('timeout', () => resolve(false));
    });
    socket.destroy();
    if (!denied) throw new Error('Direct socket was not denied');
    fs.writeFileSync('started', 'synthetic fixture\n', { flag: 'wx' });
    console.log('DIRECT_SOCKET=DENIED');
    const https = `${httpsBase}/https/${id}`;
    const wss = `${wssBase.replace(/^https:/, 'wss:')}/wss/${id}`;
    const deniedBy = code => error => error.cause?.code === code;
    if (offline) {
        await assert.rejects(fetchReceipt(https), deniedBy('BROKER_OFFLINE'));
        await assert.rejects(exchange(wss), /network error/);
        console.log('HTTPS=DENIED_OFFLINE');
        console.log('WSS=DENIED_OFFLINE');
    } else {
        await assert.rejects(fetchReceipt(`https://127.0.0.1:${localPort}/probe`), deniedBy('BROKER_PRIVATE'));
        await assert.rejects(fetchReceipt('https://192.168.1.1/probe'), deniedBy('BROKER_PRIVATE'));
        assert.equal(await fetchReceipt(https), `https:${id}\n`);
        assert.equal(await exchange(wss), `wss:${id}`);
        console.log('PRIVATE=DENIED');
        console.log('HTTPS=PASS');
        console.log('WSS=PASS');
    }
}

run().finally(transport.close).catch(error => {
    console.error(error);
    process.exitCode = 1;
});
