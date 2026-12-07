#!/usr/bin/env node
// composer-radius-concentric.spec.mjs — 输入条胶囊「对称圆润 + 与外框和谐」判据
// （作者令 2026-12-07 05:40：「输入框的那个胶囊的样式 尽量和外边的框保持和谐 但是也还是要维持胶囊的样式」）
//
// 判据（先红后绿）：
//   1. 四角对称胶囊：左下状态胶囊与右下模型胶囊四角圆角相等且等于 h/2（|tl - h/2| <= 0.5，
//      |tl - tr| <= 0.5, |tl - br| <= 0.5, |tl - bl| <= 0.5），绝无 1px 尖顶/平顶角。
//   2. 与外框和谐同心：|R_pill - (R_outer - inset)| <= 0.5px，且左/右贴边距与底贴边距相等（<= 0.5px）。
//   3. 彩虹拖条轨道：两端圆角由 --nf-conc-r-rail 推导，且滑块与两枚胶囊纵向居中对齐（|cy_slider - cy_chip| <= 0.5px）。
//   4. 附件/语音光球/发送键保持正圆，附件按钮位于角弧外。
//   5. 单源联动：改 #input-bar 的 --nf-conc-h（如 22px -> 20px），两枚胶囊高度与四角圆角同步变为 20px / 10px。
//   6. 桌面 1440×900 / 手机 390×844 × 浅/深 四档全成立。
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

<<<<<<< HEAD
    // 读样式表中 ::-webkit-slider-runnable-track 的 border-radius 声明与解析值
    let trackRuleRadius = null;
    for (const sheet of document.styleSheets) {
      let rules;
      try { rules = sheet.cssRules; } catch { continue; }
      for (const rule of rules) {
        if (rule.selectorText && rule.selectorText.includes('.composer-think-slider::-webkit-slider-runnable-track')) {
          trackRuleRadius = rule.style.borderRadius || rule.style.getPropertyValue('border-radius');
        }
      }
    }
    // 解析 --nf-conc-r-rail 与 --nf-think-rail-h 在 #input-bar 上的实际像素值
    const probeEl = document.createElement('div');
    probeEl.style.position = 'absolute';
    probeEl.style.visibility = 'hidden';
    probeEl.style.height = 'var(--nf-think-rail-h, 6px)';
    probeEl.style.borderRadius = trackRuleRadius || '0px';
    bar.appendChild(probeEl);
    const probeCs = getComputedStyle(probeEl);
    const trackResolvedRadius = num(probeCs.borderTopLeftRadius);
    const trackHeight = num(probeCs.height);
    probeEl.remove();

    const insetRail = +(sl.insetBottom + (sl.h - trackHeight) / 2).toFixed(2);
    const expectedRail = +Math.min(rOuterBL - insetRail, trackHeight / 2).toFixed(2);

    // 单源联动探针：临时改 --nf-conc-h 为 20px，读状态/模型胶囊高度与四角圆角是否同步变为 20px / 10px
    const prevH = bar.style.getPropertyValue('--nf-conc-h');
    bar.style.setProperty('--nf-conc-h', '20px');
    const stAfterCs = getComputedStyle(status);
    const mdAfterCs = getComputedStyle(model);
    const stAfterH = +status.getBoundingClientRect().height.toFixed(2);
    const mdAfterH = +model.getBoundingClientRect().height.toFixed(2);
    const stAfterR = num(stAfterCs.borderTopLeftRadius);
    const mdAfterR = num(mdAfterCs.borderTopLeftRadius);
    if (prevH) bar.style.setProperty('--nf-conc-h', prevH);
    else bar.style.removeProperty('--nf-conc-h');
=======
    // 单源联动探针：临时改 --nf-conc-r-outer 为 18px，读状态/模型胶囊是否同步变为 13px
    const prevOuter = bar.style.getPropertyValue('--nf-conc-r-outer');
    bar.style.setProperty('--nf-conc-r-outer', '18px');
    const stAfter = num(getComputedStyle(status).borderBottomLeftRadius);
    const mdAfter = num(getComputedStyle(model).borderBottomRightRadius);
    if (prevOuter) bar.style.setProperty('--nf-conc-r-outer', prevOuter);
    else bar.style.removeProperty('--nf-conc-r-outer');
>>>>>>> feat/thinking-effort-select-20261207

    return {
      rOuterBL, rOuterBR,
      status: st,
      model: md,
      think: th,
      attach: att,
      send: snd,
      voice: vce,
      singleSource: { testH: 20, statusH: stAfterH, modelH: mdAfterH, statusR: stAfterR, modelR: mdAfterR, expectedH: 20, expectedR: 10 },
    };
  });

  const isSymPill = (g) => {
    const target = g.h / 2;
    return Math.abs(g.tl - target) <= 0.5
      && Math.abs(g.tr - target) <= 0.5
      && Math.abs(g.br - target) <= 0.5
      && Math.abs(g.bl - target) <= 0.5
      && g.tl >= 8;
  };

  // Leg 1: 左下状态胶囊对称圆润 + 与外框和谐同心
  const stExpected = +(probe.rOuterBL - probe.status.insetBottom).toFixed(2);
  const stDiff = Math.abs(probe.status.bl - stExpected);
  const stSymInset = Math.abs(probe.status.insetLeft - probe.status.insetBottom);
  const stSymPill = isSymPill(probe.status);
  rec(`[${tag}] L1 状态胶囊对称圆润且与外框和谐 (|R_pill - (R_outer - d)| <= 0.5)`,
    stSymPill && stDiff <= 0.5 && stSymInset <= 0.5,
    { rOuter: probe.rOuterBL, h: probe.status.h, d_left: probe.status.insetLeft, d_bottom: probe.status.insetBottom, tl: probe.status.tl, tr: probe.status.tr, br: probe.status.br, bl: probe.status.bl, expected: stExpected, diff: +stDiff.toFixed(2) });

  // Leg 2: 右下模型胶囊对称圆润 + 与外框和谐同心
  const mdExpected = +(probe.rOuterBR - probe.model.insetBottom).toFixed(2);
  const mdDiff = Math.abs(probe.model.br - mdExpected);
  const mdSymInset = Math.abs(probe.model.insetRight - probe.model.insetBottom);
  const mdSymPill = isSymPill(probe.model);
  rec(`[${tag}] L2 模型胶囊对称圆润且与外框和谐 (|R_pill - (R_outer - d)| <= 0.5)`,
    mdSymPill && mdDiff <= 0.5 && mdSymInset <= 0.5,
    { rOuter: probe.rOuterBR, h: probe.model.h, d_right: probe.model.insetRight, d_bottom: probe.model.insetBottom, tl: probe.model.tl, tr: probe.model.tr, br: probe.model.br, bl: probe.model.bl, expected: mdExpected, diff: +mdDiff.toFixed(2) });

<<<<<<< HEAD
  // Leg 3: 彩虹拖条轨道两端同心推导 + 纵向与胶囊居中对齐
  const trDiff = Math.abs(probe.track.resolvedRadius - probe.track.expectedRail);
  const trSourceOk = typeof probe.track.ruleRadius === 'string'
    && probe.track.ruleRadius.includes('--nf-conc-r-rail')
    && !probe.track.ruleRadius.includes('999px')
    && !probe.track.ruleRadius.includes('--ds-radius-chip');
  const slCy = probe.slider.insetBottom + probe.slider.h / 2;
  const stCy = probe.status.insetBottom + probe.status.h / 2;
  const slAlignDiff = Math.abs(slCy - stCy);
  rec(`[${tag}] L3 彩虹轨道同心表达式 + 纵向居中对齐`,
    trDiff <= 0.5 && trSourceOk && slAlignDiff <= 0.5,
    { ruleRadius: probe.track.ruleRadius, rOuter: probe.rOuterBL, d_rail: probe.track.insetRail, rRail: probe.track.resolvedRadius, expected: probe.track.expectedRail, slCy: +slCy.toFixed(2), stCy: +stCy.toFixed(2), alignDiff: +slAlignDiff.toFixed(2) });
=======
  // Leg 3: 思考强度胶囊位于底边中部（角弧外），保持与模型胶囊同款芯片圆角（< h/2，非硬胶囊）
  const thOutsideCorner = probe.think.insetLeft > probe.rOuterBL && probe.think.insetRight > probe.rOuterBR;
  const thNotPill = probe.think.bl < probe.think.h / 2 && probe.think.h === probe.model.h;
  rec(`[${tag}] L3 思考强度胶囊位于角弧外且与模型胶囊同高（非硬胶囊）`,
    thOutsideCorner && thNotPill,
    { think: probe.think, modelH: probe.model.h, rOuterBL: probe.rOuterBL, rOuterBR: probe.rOuterBR });
>>>>>>> feat/thinking-effort-select-20261207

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

<<<<<<< HEAD
  // 负例：禁止上下不对称平顶/尖顶角（tl/tr 远小于 bl/br 或 < h/2）
  const statusFlatTop = Math.abs(probe.status.tl - probe.status.bl) > 0.5 || probe.status.tl < probe.status.h / 2 - 0.5;
  const modelFlatTop = Math.abs(probe.model.tr - probe.model.br) > 0.5 || probe.model.tr < probe.model.h / 2 - 0.5;
  rec(`[${tag}] N1 负例：无平顶/尖顶不对称异形角`,
    !statusFlatTop && !modelFlatTop && trSourceOk,
    { statusFlatTop, modelFlatTop, status: { tl: probe.status.tl, bl: probe.status.bl }, model: { tr: probe.model.tr, br: probe.model.br } });
=======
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
>>>>>>> feat/thinking-effort-select-20261207

  // 单源联动
  rec(`[${tag}] S1 单源联动（改 --nf-conc-h 20px -> 盒高 20px / 圆角 10px）`,
    Math.abs(probe.singleSource.statusH - 20) <= 0.5
    && Math.abs(probe.singleSource.modelH - 20) <= 0.5
    && Math.abs(probe.singleSource.statusR - 10) <= 0.5
    && Math.abs(probe.singleSource.modelR - 10) <= 0.5,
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
