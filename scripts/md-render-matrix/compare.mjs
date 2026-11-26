import { readdir, readFile } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import { join } from 'node:path';
import { spawnSync } from 'node:child_process';
const [a,b] = process.argv.slice(2);
if (!a || !b) throw Error('usage: compare.mjs <before> <after>');
async function files(dir, prefix = '') {
  const out = [];
  for (const e of await readdir(join(dir, prefix), {withFileTypes:true})) {
    const p = join(prefix, e.name);
    if (e.isDirectory()) out.push(...await files(dir,p)); else out.push(p);
  }
  return out;
}
const af = await files(a), bf = await files(b);
let differences = 0;
for (const path of [...new Set([...af,...bf])].sort()) {
  if (!af.includes(path) || !bf.includes(path)) { console.log('MISSING', path); differences++; continue; }
  const x = await readFile(join(a,path)), y = await readFile(join(b,path));
  const hash = v => createHash('sha256').update(v).digest('hex');
  console.log(path, hash(x), hash(y), x.equals(y) ? 'SAME' : 'DIFFERENT');
  if (!x.equals(y)) { differences++; console.log(spawnSync('diff', ['-u', join(a,path), join(b,path)], {encoding:'utf8'}).stdout); }
}
if (differences) process.exitCode = 1;
