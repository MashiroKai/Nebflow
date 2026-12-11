#!/usr/bin/env node
// check-delegate-mode-slot.mjs — 三类模型归槽闸（2026-12-11 修订 2026-11-18 归槽裁定）。
//
// 作者拍板（2026-12-11 19:16）：
//   「三类模型下 kernel / dispatcher / node / subagent 本就同归『子智能体默认模型』，
//    所有 delegate- 前缀（含 mode 缺席/不识别的存量身份）统一直接归入『子智能体默认模型』槽，
//    彻底消除漏网与绕过。」
//
// Run: node scripts/check-delegate-mode-slot.mjs
// Exit 0 = all green; 1 = drift detected.

import { readFileSync, existsSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');

const FILES = {
  roles: 'src/main/scala/nebflow/core/ModelRoles.scala',
  exec: 'src/main/scala/nebflow/agent/AgentSessionExecution.scala',
  decision: 'src/main/scala/nebflow/llm/ModelDecision.scala',
  spec: 'src/test/scala/nebflow/core/ModelRolesSpec.scala',
};

const RE_PREFIX_TO_SUBAGENT = /startsWith\("delegate-"\)\s*then\s+SubagentWire\b/;
const RE_NO_LEGACY_WIRES = /\b(KernelWire|DispatcherWire|NodeWire|DelegateModeWires|SubagentFallbackSlots)\b/;
const RE_ORDER_AT_POINT =
  /slotChainOf\(\s*sessionId,\s*delegateMode\s*\)\s*match[\s\S]*?pin match[\s\S]*?Some\(p\.toAgentModelConfig\)/;
const RE_OLD_INLINE = /slotChainOf\([\s\S]*?\)\s*\.orElse\(agentModelWithPin\(freshDef\.model, effectivePin\)\)/;

const SPEC_MARKERS = [
  ['all delegate modes -> subagent', /slotOfSessionId\(.*Some\("kernel"\)\),\s*Some\("subagent"\)/],
  ['absent mode -> subagent', /slotOfSessionId\(Some\("delegate-abc123"\)\),\s*Some\("subagent"\)/],
  ['unknown mode -> subagent', /slotOfSessionId\(.*Some\("merger"\)\),\s*Some\("subagent"\)/],
];

const failures = [];
let checks = 0;

function pass(msg) { checks++; console.log(`OK:   ${msg}`); }
function fail(msg) { checks++; failures.push(msg); console.log(`FAIL: ${msg}`); }

const files = {};
for (const [key, rel] of Object.entries(FILES)) {
  const abs = join(ROOT, rel);
  if (!existsSync(abs)) { fail(`T1 scan face missing: ${rel}`); continue; }
  files[key] = readFileSync(abs, 'utf8');
}
if (Object.keys(files).length !== Object.keys(FILES).length) {
  console.log(`\nFAILED (${failures.length} problem(s)) — scan face incomplete`);
  process.exit(1);
}
pass(`T1 scan face present: ${Object.values(FILES).join(', ')}`);

if (RE_PREFIX_TO_SUBAGENT.test(files.roles)) {
  pass('T2 delegate- prefix routes directly to SubagentWire');
} else {
  fail(`T2 delegate- prefix does not route directly to SubagentWire in ${FILES.roles}`);
}

if (!RE_NO_LEGACY_WIRES.test(files.roles)) {
  pass('T3 legacy hidden slot wires (KernelWire/DispatcherWire/NodeWire/DelegateModeWires/SubagentFallbackSlots) removed from ModelRoles');
} else {
  fail(`T3 legacy hidden slot wires still present in ${FILES.roles}`);
}

if (RE_ORDER_AT_POINT.test(files.decision)) {
  pass('T4 composition order preserved at single point (ModelDecision.composeAgentModel)');
} else {
  fail(`T4 slot > pin > base composition missing in ${FILES.decision}`);
}

if (!RE_OLD_INLINE.test(files.exec)) {
  pass('T5 no inline slot > pin > base composition in AgentSessionExecution');
} else {
  fail(`T5 old inline composition returned in ${FILES.exec}`);
}

for (const [label, re] of SPEC_MARKERS) {
  if (re.test(files.spec)) pass(`T6 spec pins: ${label}`);
  else fail(`T6 spec missing assertion: ${label} (${FILES.spec})`);
}

if (failures.length === 0) {
  console.log(`\nPASS: all delegate- sessions route uniformly to the subagent slot under 3-model convergence (${checks} assertions).`);
  process.exit(0);
}
console.log(`\nFAILED (${failures.length} of ${checks} assertions):`);
for (const f of failures) console.log(`  - ${f}`);
process.exit(1);
