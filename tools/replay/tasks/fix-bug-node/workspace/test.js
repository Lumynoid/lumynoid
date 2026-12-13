const assert = require('assert');
const { slugify } = require('./slug');

assert.strictEqual(slugify('Hello, World!'), 'hello-world');
assert.strictEqual(slugify('  A   B '), 'a-b');
assert.strictEqual(slugify('Done.'), 'done');
assert.strictEqual(slugify('already-a-slug'), 'already-a-slug');
console.log('ok');
