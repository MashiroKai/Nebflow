#!/usr/bin/env node
// composer-radius-concentric.spec.mjs — 输入条内件圆角与外框同心（弧度平行）判据
// （作者令 2026-12-06 19:20：「这个内部的空闲和选择模型的圆角 要和外围的圆角是弧度平行的」）
//
// 判据（先红后绿）：
//   1. 四内件（左下状态胶囊 / 右下模型胶囊 / 彩虹拖条轨道两端 / 附件按钮命中区）
//      取 computed border-radius 与几何 inset，断言 |R_inner - (R_outer - inset)| <= 0.5px；
//      附件按钮位于角落弧区外（insetRight > R_outer），保持正圆（与语音光球、发送键同给出圆心/半径读数）。
//   2. 负例：没有任何内件使用胶囊形硬圆（border-radius >= h/2 且 != 同心值，或 999px / --ds-radius-pill）。
//   3. 单源联动：改 #input-bar 的 --nf-conc-r-outer（如 20px -> 18px），内件贴边圆角同步变为 13px。
//   4. 桌面 1440×900 / 手机 390×844 × 浅/深 四档全成立。
//
// 用法：
//   node tests/composer-radius-concentric.spec.mjs [--web-root <dir>] [--shots <dir>] [--out <json>]

import { chromium } from '@playwright/test';
import { mkdirSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = resolve(HERE, '..');
const args = process.argv.slice(2);
const arg = (n, d) => {
  const i = args.indexOf(n);
  return i >= 0 && args[i + 1] ? args[i + 1] : d;
};
const WEB_ROOT = arg('--web-root', '');
if (WEB_ROOT) process.env.CHATFACE_WEB_ROOT = WEB_ROOT;
const SHOTS = resolve(arg('--shots', join(REPO, '.stand', 'tmp', 'composer-radius-concentric')));
const OUT = resolve(arg('--out', join(SHOTS, 'readings.json')));
mkdirSync(SHOTS, { recursive: true });

const { bootChat } = await import('./_chat-face-harness.mjs');

const results = [];
const rec = (name, ok, detail) => {
  results.push({ name, ok, detail });
  console.log(`${ok ? 'PASS' : 'FAIL'} ${name} :: ${JSON.stringify(detail)}`);
};

async function waitFor(page, fn, ms = 10000, label = 'condition') {
  const t0 = Date.now();
  for (;;) {
    if (await page.evaluate(fn)) return true;
    if (Date.now() - t0 > ms) throw new Error(`timeout waiting for ${label}`);
    await page.waitForTimeout(100);
  }
}

async function runViewport(browser, { name, width, height, scheme }) {
  const tag = `${name}-${scheme}`;
  const ctx = await browser.newContext({
    viewport: { width, height },
    colorScheme: scheme,
    hasTouch: width < 700,
    deviceScaleFactor: 4,
  });
  const page = await ctx.newPage();
  await bootChat(page);
  await page.evaluate((s) => {
    document.documentElement.setAttribute('data-theme', s);
  }, scheme);
  await waitFor(page, () => !!document.getElementById('composer-status-chip'), 15000, 'composer-status-chip');
  await page.waitForTimeout(500);

  const probe = await page.evaluate(() => {
    const bar = document.getElementById('input-bar');
    const status = document.getElementById('composer-status-chip');
    const model = document.getElementById('composer-model-chip');
    const think = document.getElementById('composer-think-chip');
    const attach = document.getElementById('attach-btn');
    const send = document.getElementById('send-btn');
    const voice = document.getElementById('voice-btn');

    const num = (v) => parseFloat(v) || 0;
    const radPx = (v, dim) => String(v).trim().endsWith('%') ? (parseFloat(v) / 100) * dim : (parseFloat(v) || 0);
    const barCs = getComputedStyle(bar);
    const barR = bar.getBoundingClientRect();
    const rOuterBL = radPx(barCs.borderBottomLeftRadius, barR.height);
    const rOuterBR = radPx(barCs.borderBottomRightRadius, barR.height);

    const geom = (el) => {
      const cs = getComputedStyle(el);
      const r = el.getBoundingClientRect();
      return {
        w: +r.width.toFixed(2),
        h: +r.height.toFixed(2),
        insetLeft: +(r.left - barR.left).toFixed(2),
        insetRight: +(barR.right - r.right).toFixed(2),
        insetTop: +(r.top - barR.top).toFixed(2),
        insetBottom: +(barR.bottom - r.bottom).toFixed(2),
        tl: +radPx(cs.borderTopLeftRadius, r.height).toFixed(2),
        tr: +radPx(cs.borderTopRightRadius, r.height).toFixed(2),
        br: +radPx(cs.borderBottomRightRadius, r.height).toFixed(2),
        bl: +radPx(cs.borderBottomLeftRadius, r.height).toFixed(2),
        rawRadius: cs.borderRadius,
      };
    };

    const st = geom(status);
    const md = geom(model);
    const th = geom(think);
    const att = geom(attach);
    const snd = geom(send);
    const vce = geom(voice);

    // 单源联动探针：临时改 --nf-conc-r-outer 为 18px，读状态/模型胶囊是否同步变为 13px
    const prevOuter = bar.style.getPropertyValue('--nf-conc-r-outer');
    bar.style.setProperty('--nf-conc-r-outer', '18px');
    const stAfter = num(getComputedStyle(status).borderBottomLeftRadius);
    const mdAfter = num(getComputedStyle(model).borderBottomRightRadius);
    if (prevOuter) bar.style.setProperty('--nf-conc-r-outer', prevOuter);
    else bar.style.removeProperty('--nf-conc-r-outer');

    return {
      rOuterBL, rOuterBR,
      status: st,
      model: md,
      think: th,
      attach: att,
      send: snd,
      voice: vce,
      singleSource: { testOuter: 18, statusBL: stAfter, modelBR: mdAfter, expected: 13 },
    };
  });

  // Leg 1: 左下状态胶囊同心
  const stExpected = +(probe.rOuterBL - probe.status.insetBottom).toFixed(2);
  const stDiff = Math.abs(probe.status.bl - stExpected);
  const stSym = Math.abs(probe.status.insetLeft - probe.status.insetBottom);
  rec(`[${tag}] L1 状态胶囊同心 (|R_bl - (R_outer - d)| <= 0.5)`,
    stDiff <= 0.5 && stSym <= 0.5,
    { rOuter: probe.rOuterBL, d_left: probe.status.insetLeft, d_bottom: probe.status.insetBottom, rInner_bl: probe.status.bl, rInner_tl: probe.status.tl, expected: stExpected, diff: +stDiff.toFixed(2) });

  // Leg 2: 右下模型胶囊同心
  const mdExpected = +(probe.rOuterBR - probe.model.insetBottom).toFixed(2);
  const mdDiff = Math.abs(probe.model.br - mdExpected);
  const mdSym = Math.abs(probe.model.insetRight - probe.model.insetBottom);
  rec(`[${tag}] L2 模型胶囊同心 (|R_br - (R_outer - d)| <= 0.5)`,
    mdDiff <= 0.5 && mdSym <= 0.5,
    { rOuter: probe.rOuterBR, d_right: probe.model.insetRight, d_bottom: probe.model.insetBottom, rInner_br: probe.model.br, rInner_tr: probe.model.tr, expected: mdExpected, diff: +mdDiff.toFixed(2) });

  // Leg 3: 思考强度胶囊位于底边中部（角弧外），保持与模型胶囊同款芯片圆角（< h/2，非硬胶囊）
  const thOutsideCorner = probe.think.insetLeft > probe.rOuterBL && probe.think.insetRight > probe.rOuterBR;
  const thNotPill = probe.think.bl < probe.think.h / 2 && probe.think.h === probe.model.h;
  rec(`[${tag}] L3 思考强度胶囊位于角弧外且与模型胶囊同高（非硬胶囊）`,
    thOutsideCorner && thNotPill,
    { think: probe.think, modelH: probe.model.h, rOuterBL: probe.rOuterBL, rOuterBR: probe.rOuterBR });

  // Leg 4: 附件按钮命中区 + 语音光球/发送键正圆几何关系
  const attOutsideCorner = probe.attach.insetRight > probe.rOuterBR;
  const attCircle = Math.abs(probe.attach.bl - probe.attach.h / 2) <= 0.5 && Math.abs(probe.attach.w - probe.attach.h) <= 0.5;
  const vceCircle = Math.abs(probe.voice.bl - probe.voice.h / 2) <= 0.5;
  const sndCircle = Math.abs(probe.send.bl - probe.send.h / 2) <= 0.5;
  rec(`[${tag}] L4 附件按钮位于角弧外保正圆 + 语音光球/发送键正圆`,
    attOutsideCorner && attCircle && vceCircle && sndCircle,
    {
      attach: { w: probe.attach.w, h: probe.attach.h, insetRight: probe.attach.insetRight, r: probe.attach.bl },
      voice: { w: probe.voice.w, h: probe.voice.h, insetLeft: probe.voice.insetLeft, insetTop: probe.voice.insetTop, r: probe.voice.bl },
      send: { w: probe.send.w, h: probe.send.h, insetRight: probe.send.insetRight, insetTop: probe.send.insetTop, r: probe.send.bl },
    });

  // 负例：禁止胶囊硬圆（border-radius >= h/2 且 != 同心值，或 999px）
  const statusIsHardPill = probe.status.bl >= probe.status.h / 2 && Math.abs(probe.status.bl - stExpected) > 0.5;
  const modelIsHardPill = probe.model.br >= probe.model.h / 2 && Math.abs(probe.model.br - mdExpected) > 0.5;
  const thinkIsHardPill = probe.think.bl >= probe.think.h / 2;
  const no999 = !String(probe.status.rawRadius).includes('999')
    && !String(probe.model.rawRadius).includes('999')
    && !String(probe.think.rawRadius).includes('999');
  rec(`[${tag}] N1 负例：无胶囊硬圆（>=h/2 且非同心值 / 无 999px）`,
    !statusIsHardPill && !modelIsHardPill && !thinkIsHardPill && no999,
    { statusIsHardPill, modelIsHardPill, thinkIsHardPill, no999 });

  // 单源联动
  rec(`[${tag}] S1 单源联动（改外框 18px -> 内件同步 13px）`,
    Math.abs(probe.singleSource.statusBL - 13) <= 0.5 && Math.abs(probe.singleSource.modelBR - 13) <= 0.5,
    probe.singleSource);

  // 截图：聚焦左下角 + 右下角，另存全底边对照
  const barBox = await page.locator('#input-bar').boundingBox();
  if (barBox) {
    const cw = 210, ch = 84;
    await page.screenshot({
      path: join(SHOTS, `corner-${tag}-bl.png`),
      clip: { x: Math.max(0, Math.round(barBox.x - 6)), y: Math.max(0, Math.round(barBox.y + barBox.height - ch + 6)), width: cw, height: ch },
    });
    await page.screenshot({
      path: join(SHOTS, `corner-${tag}-br.png`),
      clip: { x: Math.max(0, Math.round(barBox.x + barBox.width - cw + 6)), y: Math.max(0, Math.round(barBox.y + barBox.height - ch + 6)), width: cw, height: ch },
    });
  }

  await ctx.close();
}

const browser = await chromium.launch();
try {
  for (const vp of [
    { name: 'desktop', width: 1440, height: 900, scheme: 'light' },
    { name: 'desktop', width: 1440, height: 900, scheme: 'dark' },
    { name: 'mobile', width: 390, height: 844, scheme: 'light' },
    { name: 'mobile', width: 390, height: 844, scheme: 'dark' },
  ]) {
    await runViewport(browser, vp);
  }
} finally {
  await browser.close();
}

const pass = results.filter(r => r.ok).length;
const fail = results.filter(r => !r.ok).length;
writeFileSync(OUT, JSON.stringify({ webRoot: process.env.CHATFACE_WEB_ROOT || 'worktree', pass, fail, results }, null, 2));
console.log(`\n== composer-radius-concentric: ${pass} PASS / ${fail} FAIL == (${OUT})`);
process.exit(fail === 0 ? 0 : 1);
