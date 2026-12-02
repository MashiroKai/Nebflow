// agent-cancel-confirm-static.test.mjs — 人工取消闸的**源码级**结构钉（误取消 #3270 事故批）
//
// 目的：行为面由 tests/agent-cancel-confirm.spec.mjs（真浏览器 + 真 WS 帧）覆盖；本文件
// 只钉那些「换个人来写就会悄悄破掉」的结构事实——新增一条人工取消入口时，若绕过确认闸
// （直发 cancelAgent）或绕过共用弹窗，这里必红。
//
// 依据（作者令 2026-11-28）：取消后台智能体一定要弹窗确认；复用现有产品确认弹窗与共同
// 取消入口；后台**命令**取消与程序化 API 语义不动。
//
// 跑法：node --test tests/agent-cancel-confirm-static.test.mjs

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { join, dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

// AGENT_CANCEL_WEB_ROOT（与行为 spec 同名变量）：把本钉跑在**另一份** web 源码上，
// 用来取得「修前红 / 修后绿」的机械证据；缺省 = 本工作树的源码。
const WEB = process.env.AGENT_CANCEL_WEB_ROOT
  ? resolve(process.env.AGENT_CANCEL_WEB_ROOT)
  : join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web');
const JS = join(WEB, 'js');
const read = (p) => readFileSync(join(WEB, p), 'utf8');

/** js/ 下全部模块（含子目录）。 */
function allJs(dir = JS, out = []) {
  for (const e of readdirSync(dir, { withFileTypes: true })) {
    if (e.isDirectory()) allJs(join(dir, e.name), out);
    else if (e.name.endsWith('.js')) out.push(join(dir, e.name));
  }
  return out;
}

/** 去掉行注释与块注释（结构断言不该被注释里的样例代码带偏）。 */
function stripComments(src) {
  return src.replace(/\/\*[\s\S]*?\*\//g, '').replace(/^[ \t]*\/\/.*$/gm, '');
}

const CANCEL_SEND = /sendWs\(\s*\{\s*type:\s*'cancelAgent'/;

test('① 唯一的 cancelAgent 发送点是 managePanel 的 requestStopSession（人只能在确认后走到它）', () => {
  const senders = allJs()
    .filter((f) => CANCEL_SEND.test(stripComments(readFileSync(f, 'utf8'))))
    .map((f) => f.slice(JS.length + 1).split('\\').join('/'));
  assert.deepEqual(senders, ['managePanel.js'],
    '人工/界面层的 cancelAgent 发送点必须只剩 managePanel.js 一处；新增入口请走共用取消入口');
});

test('② managePanel 提供共用确认闸 confirmStopSession，且停止原语只由该闸调用', () => {
  const src = stripComments(read('js/managePanel.js'));
  assert.match(src, /export function confirmStopSession\(/, '确认闸必须导出（人工入口共用）');
  assert.match(src, /export function requestStopSession\(/, '停止原语保留（非交互复用点）');
  // 闸内：确认回调里发的是开窗时捕获的 sessionId（绑定原目标），不是「当前是谁」。
  // 闸体（含失败关闭用的 openCancelConfirm）：确认回调里发的是开窗时捕获的 sessionId
  // （绑定原目标），不是「当前是谁」。
  const gate = src.slice(src.indexOf('function openCancelConfirm'),
    src.indexOf('export function bindManageActions'));
  assert.match(gate, /requestStopSession\(sessionId\)/, '确认回调必须发原目标 id');
  assert.match(gate, /if \(fired\) return;/, '同一窗内必须恰一次');
  assert.match(gate, /focus: 'keep'/, '默认焦点必须是保留/返回');
  assert.match(gate, /keepLabel: t\('manage\.cancelKeep'\)/, '保留键必须明写为保留');
  assert.match(gate, /confirmLabel: t\('manage\.cancelConfirm'\)/, '确认键文案必须与「取消对话框」区分');
  assert.match(gate, /isCancelTargetGone/, '目标已终结必须无害退出');
});

test('③ 四条人工入口全部走共用确认闸（弹窗页脚/手机悬浮钮、面板行删除、错误恢复取消任务）', () => {
  const popup = stripComments(read('js/bgAgentPopup.js'));
  assert.match(popup, /bindManageActions\(\s*bar,\s*\(\)\s*=>\s*currentStepId,\s*\(\)\s*=>\s*\(\{/,
    '后台 agent 弹窗必须把目标名/状态交给确认闸（桌面页脚 + 手机悬浮钮同一监听）');
  const flow = stripComments(read('js/flowAgentPopup.js'));
  assert.match(flow, /bindManageActions\(\s*bar,\s*\(\)\s*=>\s*currentStepId,\s*\(\)\s*=>\s*\(\{/,
    'flow 弹窗同款');
  const panel = stripComments(read('js/main/bgAgents.js'));
  assert.match(panel, /import \{[^}]*confirmStopSession[^}]*\} from '\.\.\/managePanel\.js'/, '面板必须复用共用闸');
  assert.doesNotMatch(panel, /requestStopSession\(/, '面板不得直呼停止原语（会绕过确认）');
  const err = stripComments(read('js/errorRecovery.js'));
  assert.match(err, /import \{[^}]*confirmStopSession[^}]*\} from '\.\/managePanel\.js'/,
    '「取消任务」必须复用共用闸');
  assert.doesNotMatch(err, CANCEL_SEND, '错误恢复卡不得直发 cancelAgent');
});

test('④ 关闭路径只关不发：hideModals 清空待确认账本（悬空回调不得在下一次确认时误发）', () => {
  const src = stripComments(read('js/modal.js'));
  const hide = src.slice(src.indexOf('export function hideModals'), src.indexOf('export function confirmNewSession'));
  assert.match(hide, /pendingConfirmCallback = null;/, 'Esc/返回/遮罩关闭必须清空待确认回调');
  assert.match(hide, /pendingAltCallback = null;/);
  // 确认路径：先把账本摘下来再执行（重复点确认不可能二次发送）。
  const confirm = src.slice(src.indexOf('export function confirmDeleteSession'));
  assert.match(confirm, /pendingConfirmCallback = null;[\s\S]*?cb\(\);/, '确认回调必须摘账后执行');
  // 每个打开路径都复位定制文案（保留键/确认键），定制态不残留。
  const resets = (src.match(/resetDeleteBoxLabels\(\)/g) || []).length;
  assert.ok(resets >= 4, `四个打开路径都要复位文案（实测 ${resets} 处）`);
});

test('⑤ 语义边界：后台命令取消与程序化 API 不走本闸（不改语义）', () => {
  const mp = stripComments(read('js/managePanel.js'));
  assert.doesNotMatch(mp, /cancelBackgroundJob/, '后台**命令**取消是另一条腿，不得被并入智能体确认闸');
  const main = stripComments(read('js/main.js'));
  assert.match(main, /type:\s*'cancelBackgroundJob'/, '后台命令取消仍由 main.js 直发（语义不动）');
  // 程序化面在后端（AgentControlTool）——前端闸不得替它加交互。
  const ctl = stripComments(readFileSync(join(dirname(fileURLToPath(import.meta.url)), '..',
    'src', 'main', 'scala', 'nebflow', 'core', 'tools', 'AgentControlTool.scala'), 'utf8'));
  assert.doesNotMatch(ctl, /confirmStopSession|showConfirm/, '程序化 API 不经过前端确认闸');
});

test('⑥ 双语文案齐备（目标名 + 后果 + 两枚动作键）', () => {
  for (const loc of ['js/locales/zh-CN.js', 'js/locales/en.js']) {
    const src = read(loc);
    for (const k of ['manage.cancelTitle', 'manage.cancelTarget', 'manage.cancelConsequence',
      'manage.cancelConfirm', 'manage.cancelKeep', 'manage.cancelUnavailable']) {
      assert.ok(src.includes(`'${k}'`), `${loc} 缺 ${k}`);
    }
  }
  // 目标名与后果必须是两个独立句子（弹窗要把「取消谁」和「会怎样」都说清）。
  assert.match(read('js/managePanel.js'), /manage\.cancelTarget[\s\S]*manage\.cancelConsequence/,
    '弹窗正文必须同时带上目标名与取消后果');
});

test('⑦ 失败关闭（续验 #3297）：宿主缺失/打开抛错 ⇒ 零取消请求 + 可见提示，且不挂账', () => {
  const mp = stripComments(read('js/managePanel.js'));
  const gate = mp.slice(mp.indexOf('function openCancelConfirm'),
    mp.indexOf('export function bindManageActions'));
  // 宿主缺失 ⇒ 直接不开窗（不再「按既有契约直发一次」）。
  assert.match(gate, /if \(!canShowConfirm\(\)\) return false;/, '宿主缺失必须直接返回 false');
  // 打开途经 showConfirm 且带 failClosed；抛错被吃掉并摘掉可能已挂上的账本。
  assert.match(gate, /failClosed: true/, '必须声明失败关闭');
  assert.match(gate, /catch \{[\s\S]*?disarmConfirm\(onConfirm\);[\s\S]*?return false;/,
    '打开抛错必须摘账并返回 false');
  // 闸体里 cancelAgent 发送点只能有一处（确认回调内，绑原目标）。
  const sends = (gate.match(/requestStopSession\(/g) || []).length;
  assert.equal(sends, 1, `闸内只允许一处 requestStopSession（实测 ${sends}）`);
  // 失败关闭的可见提示走既有通知单源，且连通知宿主缺失也不许抛。
  assert.match(mp, /function notifyCancelUnavailable\(\)[\s\S]*?try \{[\s\S]*?showToast\(t\('manage\.cancelUnavailable'\)[\s\S]*?catch \{/,
    '提示必须复用 showToast 且 try/catch 兜底（无通知宿主 = 零副作用）');
  assert.match(gate, /onUnavailable\?\.\(\)/, '入口需要知道「没问成」以便保留自身状态');

  // 弹窗侧：宿主「游离出文档」也算不可弹；failClosed 分支绝不代执行。
  const md = stripComments(read('js/modal.js'));
  assert.match(md, /export function canShowConfirm\(\) \{[\s\S]*?isConnected/,
    'canShowConfirm 必须要求宿主已接入文档（游离元素的「弹过」是假象）');
  const sc = md.slice(md.indexOf('export function showConfirm'), md.indexOf('// --- Drop conflict dialog'));
  assert.match(sc, /if \(!opts\.failClosed\) onConfirm\?\.\(\);/, 'failClosed 不得代执行确认动作');
  assert.match(sc, /return true;/, '真开了窗要返回 true');

  // 面板入口：没问成 ⇒ 行留着（不得「移走了却还在跑」）。
  const panel = stripComments(read('js/main/bgAgents.js'));
  assert.match(panel, /onUnavailable: \(\) => \{ unavailable = true; \}/, '面板必须记录「没问成」');
  assert.match(panel, /if \(!asked && !unavailable\) hideRow\(\);/, '没问成时不得移行');
});
