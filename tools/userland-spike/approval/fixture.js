// SPDX-License-Identifier: Apache-2.0
const fs = require('node:fs');
const net = require('node:net');

async function run() {
    const socket = net.createConnection({ host: '127.0.0.1', port: 1, timeout: 1000 });
    const denied = await new Promise(resolve => {
        socket.once('error', error => resolve(error.code === 'EPERM' || error.code === 'EACCES'));
        socket.once('connect', () => resolve(false));
        socket.once('timeout', () => resolve(false));
    });
    socket.destroy();
    if (!denied) throw new Error('Direct socket was not denied');
    fs.writeFileSync('started', 'synthetic fixture\n', { flag: 'wx' });
    console.log('DIRECT_SOCKET=DENIED');
    console.log('BROKER_REQUEST');
    const byte = Buffer.alloc(1);
    if (fs.readSync(40, byte, 0, 1, null) !== 1 || !['Y', 'N'].includes(byte.toString())) {
        throw new Error('No receipt or denial from the app');
    }
    console.log(`BROKER_REPLY=${byte}`);
}

run().catch(error => {
    console.error(error.message);
    process.exitCode = 1;
});
