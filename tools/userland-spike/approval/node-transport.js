// SPDX-License-Identifier: Apache-2.0
const { isIP, Socket } = require('node:net');
const { createInterface } = require('node:readline');
const { Duplex } = require('node:stream');
const { connect: connectTls } = require('node:tls');
const { Agent, setGlobalDispatcher } = require('./undici');

const input = new Socket({ fd: 40, readable: true, writable: false });
const channels = new Map();
let nextId = 0;

function failure(code) {
    return Object.assign(new Error(`Transport broker: ${code}`), { code });
}

function send(action, id, body = '') {
    return `NB ${action} ${id}${body ? ` ${body}` : ''}\n`;
}

class BrokerPipe extends Duplex {
    constructor(id) {
        super();
        this.id = id;
    }

    _read() {}

    _write(chunk, _encoding, done) {
        let offset = 0;
        const writeNext = error => {
            if (error || offset === chunk.length) {
                done(error);
                return;
            }
            const end = Math.min(offset + 1024, chunk.length);
            const frame = send('DATA', this.id, chunk.toString('base64', offset, end));
            offset = end;
            process.stdout.write(frame, writeNext);
        };
        writeNext();
    }

    _destroy(error, done) {
        if (channels.delete(this.id)) process.stdout.write(send('CLOSE', this.id));
        done(error);
    }
}

function open({ hostname, protocol, port }, callback) {
    if (protocol !== 'https:' || !hostname || /\s/.test(hostname)) {
        callback(failure('BROKER_PROTOCOL'));
        return;
    }
    const id = ++nextId;
    const pipe = new BrokerPipe(id);
    const timer = setTimeout(() => pipe.destroy(failure('BROKER_TIMEOUT')), 8000);
    let waiting = true;
    function ready(error, stream) {
        if (!waiting) return;
        waiting = false;
        clearTimeout(timer);
        callback(error, stream);
    }
    pipe.on('error', ready);
    pipe.once('close', () => ready(failure('BROKER_CLOSED')));
    channels.set(id, {
        pipe,
        upgrade() {
            const host = hostname.replace(/^\[|\]$/g, '');
            const socket = connectTls({ socket: pipe, host, servername: isIP(host) ? undefined : host,
                rejectUnauthorized: true, ALPNProtocols: ['http/1.1'] });
            socket.once('error', ready);
            socket.once('secureConnect', () => ready(null, socket));
        },
    });
    process.stdout.write(send('OPEN', id, `${hostname} ${port || 443}`));
}

const lines = createInterface({ input, crlfDelay: Infinity });
lines.on('line', line => {
    const [kind, ref, value] = line.split(' ');
    const channel = channels.get(Number(ref));
    if (!channel) return;
    if (kind === 'OPEN') channel.upgrade();
    else if (kind === 'DATA' && value) channel.pipe.push(Buffer.from(value, 'base64'));
    else if (kind === 'EOF') channel.pipe.push(null);
    else if (kind === 'DENY' && value) channel.pipe.destroy(failure(`BROKER_${value}`));
    else channel.pipe.destroy(failure('BROKER_BAD_REPLY'));
});
lines.on('close', () => {
    for (const { pipe } of channels.values()) pipe.destroy(failure('BROKER_CLOSED'));
});
input.on('error', () => lines.close());

const agent = new Agent({ connect: open });
setGlobalDispatcher(agent);

async function close() {
    try {
        await agent.destroy();
    } finally {
        lines.close();
        input.destroy();
    }
}

module.exports = { close };
