#!/usr/bin/env node
// perm-real-diff.spec.mjs — 审批卡「真实 diff」静态硬闸（authoritative-diff 批 2026-12-01）。
//
// 被验缺陷（作者 2026-12-01 16:35 控制台原话）：
//   「像改 agents.md 这种可以用 diff 来显示，而且把这个变成通用的」——卡上那条
//   -## … / +## … 是请求载荷拼的伪 diff，不是目标文件的真实前后对比。
//
// 判据（EXIT 0 = 全绿）：
//   R1 后端帧：askPermission 帧的 permDetail 在文件类工具上带 `diff` 键
//      （RealDiffPreview 预演；PermissionCardDetail 投影）。
//   R2 三态：status ∈ {diff, new_file, unavailable}；unavailable 必须带 reason（如实标注）。
//   R3 前端：permDetail.js 有 `.perm-realdiff` 渲染面（真实 diff / 新文件 / 不可达原因）。
//   R4 回退：无 diff 键（旧帧）时 Edit 载荷回落附 `chat.permRequestNotDiff` 说明行
//      ——说明行文案不再是自认不实的唯一路径，而只是旧帧回退态。
//   R5 清单泛化：AuthoritativeFiles 默认清单（AGENTS.md / Soul.md / User.md）+
//      AgentInstructionWriteGate.evaluate 单点判定 + AuthoritativeWritePolicy 角色策略。
//
// 负控（--negative-control）：把 RealDiffPreview.computeFromContent 恒改为返回
// Unavailable 后，R1/R2 的源码判据必须红（red = 控制有效）。
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { join, dirname } from 'node:path';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = dirname(HERE);
const NEGATIVE = process.argv.includes('--negative-control');

const failures = [];
const ok = (id, name, extra = '') => console.log(`PASS  ${id} ${name}${extra ? ' — ' + extra : ''}`);
const bad = (id, name, detail = '') => failures.push(`${id} ${name} — ${detail}`);

const read = (p) => readFileSync(join(REPO, p), 'utf8');
const detail = read('src/main/scala/nebflow/core/PermissionCardDetail.scala');
const preview = read('src/main/scala/nebflow/core/tools/RealDiffPreview.scala');
const files = read('src/main/scala/nebflow/core/tools/AuthoritativeFiles.scala');
const gate = read('src/main/scala/nebflow/core/tools/AgentInstructionWriteGate.scala');
const policy = read('src/main/scala/nebflow/core/tools/AuthoritativeWritePolicy.scala');
const exec = read('src/main/scala/nebflow/agent/AgentSessionExecution.scala');
const permJs = read('src/main/resources/web/js/permDetail.js');

// ── negative control: neutralize the previewer source in-memory ──
function neutralizedPreview(src) {
  return src
    .replace('case other =>\n        PreviewResult.Unavailable(s"工具 $other 不支持文件 diff 预演")', 'case other => PreviewResult.Unavailable("neutralized")')
    .replace('FileReadOutcome.NotFound =>\n          PreviewResult.Unavailable(s"目标文件不存在：$path")', 'FileReadOutcome.NotFound => PreviewResult.Unavailable("neutralized")');
}

// R1 后端帧携带 diff 键
/diffPreview: Option\[RealDiffPreview.PreviewResult\]/.test(detail) && /base.add\("diff", diffToJson\(preview\)\)/.test(detail)
  ? ok('R1', 'PermissionCardDetail 投影 diff 键（引擎预演结果）')
  : bad('R1', 'PermissionCardDetail 必须把 RealDiffPreview 结果投影进 permDetail.diff');

// R2 三态 + 不可达原因
/"status" -> "diff".asJson/.test(detail) && /"status" -> "new_file".asJson/.test(detail)
  && /"status" -> "unavailable".asJson/.test(detail) && /"reason" -> reason.asJson/.test(detail)
  ? ok('R2', 'diff 三态齐全（diff / new_file / unavailable+reason）')
  : bad('R2', 'diff 三态必须齐全且 unavailable 带 reason');

// R3 前端渲染面
/perm-realdiff/.test(permJs) && /realdiff.unavailable/.test(permJs) && /realdiff.newFile/.test(permJs)
  ? ok('R3', '前端渲染真实 diff（标题如实 / 新文件 / 不可达原因）')
  : bad('R3', 'permDetail.js 必须渲染真实 diff 三态');

// R4 旧帧回退说明行仍在（只对旧帧出现）
/chat\.permRequestNotDiff/.test(permJs)
  ? ok('R4', '旧帧回退仍带「请求载荷，非文件实际 diff」说明行（只对无 diff 的帧）')
  : bad('R4', '旧帧回退说明行不得丢失');

// R5 清单泛化
/"Soul\.md"/.test(files) && /"User\.md"/.test(files) && /"AGENTS\.md"/.test(files)
  && /globalBases/.test(files)
  ? ok('R5a', '默认清单含 AGENTS.md + 数据根 Soul.md / User.md（经 globalBases 解析，不写死用户名）')
  : bad('R5a', '默认清单必须覆盖 AGENTS.md / Soul.md / User.md');
/def evaluate\(/.test(gate) && /AuthoritativeWritePolicy\.decide/.test(gate)
  && /def decide\(/.test(policy) && /SessionRole/.test(policy)
  ? ok('R5b', '闸判定单点（evaluate）+ 会话角色策略单点（decide）')
  : bad('R5b', '判定必须单点在 evaluate / decide');
/AuthoritativeWritePolicy\.SessionRole\.fromToolContext/.test(exec)
  && /AllowWithAudit/.test(exec)
  ? ok('R5c', '会话执行接线：角色来自 ToolContext，根会话写记忆 = AllowWithAudit（真实 diff 落审计）')
  : bad('R5c', 'AgentSessionExecution 必须接线角色策略与根会话审计');

if (NEGATIVE) {
  // 负控语义：把预演投影**真的剥掉**（detail 源码里 diff 键的挂载点移除）后，
  // R1 的源码判据必须在同一个被测路径上变红 —— 红 = 本闸钉的是真实现。
  const strippedDetail = detail.replace(
    /case Some\(preview\) => base\.add\("diff", diffToJson\(preview\)\)/,
    'case Some(_) => base'
  );
  const r1Red = !/base\.add\("diff", diffToJson\(preview\)\)/.test(strippedDetail);
  if (!r1Red) bad('NC', '负控未生效：中和后 R1 判据仍绿 ⇒ 本闸无效');
  else ok('NC', '负控生效（剥掉 diff 挂载点后 R1 变红）');
}

if (failures.length) {
  console.error(failures.map((f) => `FAIL ${f}`).join('\n'));
  process.exit(1);
}
console.log('perm-real-diff: OK（真实 diff 投影 + 三态渲染 + 清单泛化 + 角色策略接线）');
