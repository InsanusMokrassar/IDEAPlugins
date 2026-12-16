// Instantiate the actual core module with its complete embedded payload. The official
// OpenIDEA checker separately verifies component imports, exports and manifest linking.
import assert from 'node:assert/strict';
import fs from 'node:fs';

const files = process.argv.slice(2);
assert.ok(files.length, 'Pass packaged plugin.wasm files');
for (const file of files) {
  const component = fs.readFileSync(file);
  assert.deepEqual([...component.subarray(0, 8)], [0, 97, 115, 109, 13, 0, 1, 0]);
  let offset = 8;
  let largest;
  while (offset < component.length) {
    const kind = component[offset++];
    let size = 0, shift = 0, byte;
    do {
      byte = component[offset++];
      size += (byte & 127) * 2 ** shift;
      shift += 7;
      assert.ok(shift <= 35 && offset <= component.length, 'Invalid component section');
    } while (byte & 128);
    assert.ok(offset + size <= component.length);
    if (kind === 1 && (!largest || size > largest.length)) largest = component.subarray(offset, offset + size);
    offset += size;
  }
  assert.ok(largest, 'Missing core module');
  const module = new WebAssembly.Module(largest);
  const imports = {};
  for (const item of WebAssembly.Module.imports(module)) {
    assert.equal(item.kind, 'function', `Unexpected import ${item.module}/${item.name}`);
    (imports[item.module] ??= {})[item.name] = () => { throw new Error(`Unexpected host call during initialization: ${item.name}`); };
  }
  const instance = new WebAssembly.Instance(module, imports);
  instance.exports._initialize?.();
  const initial = instance.exports.memory.buffer.byteLength;
  // Leave at least 64 MiB for Rust state, graph JSON and canonical ABI allocations
  // inside the host's 256 MiB per-plugin limit, then exercise its actual allocator.
  assert.ok(initial + (64 << 20) <= 256 << 20, `${file}: insufficient Wasm heap headroom`);
  const allocate = instance.exports.cabi_realloc;
  assert.equal(typeof allocate, 'function');
  const chunk = allocate(0, 0, 1, 4 << 20);
  assert.ok(chunk > 0);
  assert.ok(instance.exports.memory.buffer.byteLength <= 256 << 20);
  console.log(`${file}: initialized ${(initial / (1 << 20)).toFixed(1)} MiB; 4 MiB staging allocation passed`);
}
