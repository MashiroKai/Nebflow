import * as THREE from "three";

// motion-toolkit · three-template 交互场景模板（四模式增量）
// ① 爆炸视图：E 键/按钮切换，0.8s 缓动过渡，各零件沿装配轴拉开；
// ② 键盘步进：←→/空格逐步讲解，焦点零件呼吸高亮、其余减淡，底部旁白字幕；
// ③ 待机巡游：8s 无输入后缓慢环绕，任何输入即停；
// ④ reduced-motion 静帧：matchMedia 检测——过渡直落、无巡游无呼吸、脏标记按需渲染。
// URL 参数（headless 实拍确定性用）：?step=N 直达第 N 步（1=总览，2..7=零件）；?explode=1 初始即爆炸态。
//
// 模板用法：换对象只改 PARTS / STEPS 两表 + 重写几何构建段（齿轮用「齿数=构造」范式，
// 传动比等数值由几何本身保证，不另设假数）。主题跟随 / 字幕条 / 步进点 UI 沿用
// rc_charge_scene.js 同款（配色取 core §3 变量表）。
//
// 示例对象：单级齿轮减速副。主动轮 12 齿（节圆半径 0.45）、从动轮 24 齿（0.90），
// 模数一致 ⇒ 传动比 2:1、中心距 = 0.45 + 0.90 = 1.35，均为构造值非测量值。

// ---------- 零件表（home=装配位偏移，blown=爆炸位偏移；组原点=装配定位点） ----------
const PARTS = [
  { key: "base",   label: "基座",             home: [0, 0, 0],       blown: [0, -1.0, 0] },
  { key: "shaftA", label: "输入轴",           home: [0, 0, 0],       blown: [-1.4, 0, 0] },
  { key: "gearA",  label: "主动轮（12 齿）",  home: [0, 0, 0],       blown: [-0.7, 0, 0] },
  { key: "gearB",  label: "从动轮（24 齿）",  home: [0, 0, 0],       blown: [0.7, 0, 0] },
  { key: "shaftB", label: "输出轴",           home: [0, 0, 0],       blown: [1.4, 0, 0] },
  { key: "cover",  label: "上盖",             home: [0, 0, 0],       blown: [0, 1.3, 0] },
];

// ---------- 分步脚本（旁白字幕 = 对象即解释：每步讲这一件干什么、为什么长这样） ----------
const STEPS = [
  { n: "○", title: "总览", focus: [],
    narr: "单级齿轮减速副：输入轴带动 12 齿主动轮，与输出轴上的 24 齿从动轮啮合。E 键看爆炸视图，←→ 键逐件讲解。" },
  { n: "①", title: "基座", focus: ["base"],
    narr: "基座把每根轴的位置固定下来。两轴中心距 1.35（= 主动轮 0.45 + 从动轮 0.90 的节圆半径之和）由基座孔位保证，齿才能正确啮合。" },
  { n: "②", title: "输入轴", focus: ["shaftA"],
    narr: "输入轴与主动轮同轴，把外部转速原样引进齿轮副，自身不改变速比。" },
  { n: "③", title: "主动轮（12 齿）", focus: ["gearA"],
    narr: "齿数少的一侧：转速高、扭矩小。每个齿依次推从动轮的一个齿，齿数比就是转速比。" },
  { n: "④", title: "从动轮（24 齿）", focus: ["gearB"],
    narr: "24 齿对 12 齿：输出转速减半、扭矩加倍——传动比 = 24 ÷ 12 = 2:1。减速器的本质就是用齿数比换扭矩。" },
  { n: "⑤", title: "输出轴", focus: ["shaftB"],
    narr: "输出轴与从动轮同轴，把放大后的扭矩送往负载。" },
  { n: "⑥", title: "上盖", focus: ["cover"],
    narr: "上盖压住轴系定位、封住啮合区，四角螺栓预紧固定。" },
];

// ---------- 主题跟随 ----------
const mq = matchMedia("(prefers-color-scheme: dark)");
const rmq = matchMedia("(prefers-reduced-motion: reduce)");
let darkMode = mq.matches;
let reduced = rmq.matches;
const tText = () => (darkMode ? "#e8eaed" : "#1b1e26");
const tCard = () => (darkMode ? "rgba(27,30,38,0.82)" : "rgba(255,255,255,0.82)");
const tGrid = () => (darkMode ? 0x33384a : 0xd9dce3);
const tGridCenter = () => (darkMode ? 0x4a5164 : 0xb6bcc9);

// ---------- 渲染器 / 场景 / 相机 ----------
const stage = document.getElementById("stage");
const renderer = new THREE.WebGLRenderer({ antialias: true, alpha: true });
renderer.setPixelRatio(Math.min(devicePixelRatio, 2));
stage.appendChild(renderer.domElement);

const scene = new THREE.Scene();
const camera = new THREE.PerspectiveCamera(45, 1, 0.1, 100);
const TARGET = new THREE.Vector3(0, 1.05, 0.2);
let az = 0.72, pol = 1.12, radius = 7.4;
function applyCamera() {
  pol = Math.max(0.18, Math.min(1.38, pol));
  radius = Math.max(3.2, Math.min(11, radius));
  camera.position.set(
    TARGET.x + radius * Math.sin(pol) * Math.sin(az),
    TARGET.y + radius * Math.cos(pol),
    TARGET.z + radius * Math.sin(pol) * Math.cos(az),
  );
  camera.lookAt(TARGET);
}
applyCamera();

scene.add(new THREE.AmbientLight(0xffffff, 0.6));
const key = new THREE.DirectionalLight(0xffffff, 2.0);
key.position.set(4, 6, 3);
scene.add(key);
const fill = new THREE.DirectionalLight(0xffffff, 0.7);
fill.position.set(-4, 3, -4);
scene.add(fill);

// ---------- 网格地面（主题跟随重建） ----------
let grid = null;
function rebuildGrid() {
  if (grid) { scene.remove(grid); grid.geometry.dispose(); grid.material.dispose(); }
  grid = new THREE.GridHelper(12, 24, tGridCenter(), tGrid());
  grid.material.transparent = true;
  grid.material.opacity = 0.55;
  scene.add(grid);
}
rebuildGrid();

// ---------- 材质登记（每零件一份共享材质 ⇒ 减淡/高亮按零件整体切换） ----------
const partMats = {};
function mat(key, hex, rough, metal) {
  const m = new THREE.MeshStandardMaterial({
    color: hex, roughness: rough, metalness: metal, transparent: true,
    emissive: hex, emissiveIntensity: 0,
  });
  m.userData.baseOpacity = 1; // 减淡按此基准缩放（半透明件改这里，不被焦点逻辑拉回不透明）
  (partMats[key] ||= []).push(m);
  return m;
}

// ---------- 文字标签（CanvasTexture，主题跟随重绘） ----------
const labels = [];
function makeLabel(text, opt = {}) {
  const fs = opt.fs || 40, pad = 16;
  const cv = document.createElement("canvas");
  const draw = () => {
    const ctx = cv.getContext("2d");
    const font = `500 ${fs}px 'Microsoft YaHei', system-ui, sans-serif`;
    ctx.font = font;
    const w = Math.ceil(ctx.measureText(text).width) + pad * 2;
    const h = fs + pad * 2;
    cv.width = w; cv.height = h;
    const c2 = cv.getContext("2d");
    c2.font = font;
    c2.fillStyle = tCard();
    c2.beginPath();
    c2.roundRect(1, 1, w - 2, h - 2, 14);
    c2.fill();
    c2.strokeStyle = darkMode ? "#2a2e38" : "#e8eaed";
    c2.lineWidth = 2;
    c2.stroke();
    c2.fillStyle = tText();
    c2.textBaseline = "middle";
    c2.fillText(text, pad, h / 2 + 2);
    return { w, h };
  };
  const { w, h } = draw();
  const tex = new THREE.CanvasTexture(cv);
  tex.colorSpace = THREE.SRGBColorSpace;
  const sp = new THREE.Sprite(new THREE.SpriteMaterial({ map: tex, transparent: true, depthWrite: false }));
  const k = opt.k || 0.0031;
  sp.scale.set(w * k, h * k, 1);
  labels.push({ cv, tex, draw, k });
  return sp;
}

// ---------- 几何构建（单级齿轮减速副；数值由构造保证） ----------
// 齿轮：节圆半径 pitchR、齿数 teeth，齿沿节圆均布（齿距 = 2πr/z，两轮模数一致即可啮合）。
function makeGear(key, hex, teeth, pitchR) {
  const g = new THREE.Group();
  const m = mat(key, hex, 0.4, 0.3);
  const disc = new THREE.Mesh(new THREE.CylinderGeometry(pitchR, pitchR, 0.24, 48), m);
  disc.rotation.z = Math.PI / 2; // 轮轴向沿 X
  g.add(disc);
  const hub = new THREE.Mesh(new THREE.CylinderGeometry(0.14, 0.14, 0.36, 20), m);
  hub.rotation.z = Math.PI / 2;
  g.add(hub);
  const toothGeo = new THREE.BoxGeometry(0.24, 0.13, 0.11); // 轴向 × 径向 × 切向
  for (let i = 0; i < teeth; i++) {
    const a = (i / teeth) * Math.PI * 2;
    const t = new THREE.Mesh(toothGeo, m);
    t.position.set(0, Math.cos(a) * pitchR, Math.sin(a) * pitchR);
    t.rotation.x = a;
    g.add(t);
  }
  return g;
}
function makeShaft(key, x1, x2) {
  const g = new THREE.Group();
  const s = new THREE.Mesh(new THREE.CylinderGeometry(0.09, 0.09, x2 - x1, 16), mat(key, 0xc7a15a, 0.3, 0.7));
  s.rotation.z = Math.PI / 2;
  s.position.x = (x1 + x2) / 2;
  g.add(s);
  return g;
}

// 装配定位：两轮轴线沿 X，中心距 = 0.45 + 0.90 = 1.35（基座孔位即按此锁定）
const groups = {};
{
  const GEAR_Y = 0.75, ZA = -0.55, ZB = 0.8;
  const pos = {
    base:   [0, 0, 0],
    shaftA: [0, GEAR_Y, ZA],
    gearA:  [0, GEAR_Y, ZA],
    gearB:  [0, GEAR_Y, ZB],
    shaftB: [0, GEAR_Y, ZB],
    cover:  [0, 0, 0],
  };
  for (const p of PARTS) {
    const g =
      p.key === "gearA"  ? makeGear("gearA", 0x5e6ad2, 12, 0.45) :
      p.key === "gearB"  ? makeGear("gearB", 0xa0a8e8, 24, 0.9) :
      p.key === "shaftA" ? makeShaft("shaftA", -1.45, 0.6) :
      p.key === "shaftB" ? makeShaft("shaftB", -0.6, 1.45) :
      new THREE.Group(); // base/cover 由下方分段构建，先占组
    g.position.set(...pos[p.key]);
    scene.add(g);
    groups[p.key] = g;
  }
  // 从动轮预转半个齿距，让啮合区齿间交错
  groups.gearB.rotation.x = Math.PI / 24;
}
// 基座：底板 + 四个轴承座（把轴系垫到 y = 0.75）
{
  const g = groups.base;
  const m = mat("base", 0x8a8f98, 0.5, 0.35);
  const plate = new THREE.Mesh(new THREE.BoxGeometry(3.0, 0.22, 2.6), m);
  plate.position.set(0, 0.11, 0.2);
  g.add(plate);
  const pedGeo = new THREE.BoxGeometry(0.3, 0.53, 0.34);
  for (const [px, pz] of [[-1.15, -0.55], [1.15, -0.55], [-1.15, 0.8], [1.15, 0.8]]) {
    const ped = new THREE.Mesh(pedGeo, m);
    ped.position.set(px, 0.485, pz);
    g.add(ped);
  }
}
// 上盖：盖板（半透明，不挡机构）+ 四角螺栓
{
  const g = groups.cover;
  const m = mat("cover", 0xd8c49a, 0.55, 0.1);
  m.opacity = 0.3;
  m.depthWrite = false; // 透明盖板不写深度 ⇒ 盖板后的机构完整可见
  const plate = new THREE.Mesh(new THREE.BoxGeometry(3.0, 0.16, 2.6), m);
  plate.position.set(0, 1.95, 0.2);
  g.add(plate);
  const boltGeo = new THREE.CylinderGeometry(0.07, 0.07, 0.22, 12);
  const boltMat = mat("cover", 0x8a8f98, 0.35, 0.7);
  for (const [bx, bz] of [[-1.25, -0.85], [1.25, -0.85], [-1.25, 1.25], [1.25, 1.25]]) {
    const b = new THREE.Mesh(boltGeo, boltMat);
    b.position.set(bx, 2.14, bz);
    g.add(b);
  }
}
// 标签（挂在零件组内 ⇒ 爆炸时随组移动）
const LABEL_AT = {
  base:   [0, 0.45, -1.45],
  shaftA: [-1.15, 0.45, 0],
  gearA:  [-0.55, 0.95, -0.5],
  gearB:  [0.3, 1.5, 0.35],
  shaftB: [1.35, 0.5, 0],
  cover:  [0, 0.6, 0],
};
for (const p of PARTS) {
  const lab = makeLabel(p.label);
  lab.position.set(...LABEL_AT[p.key]);
  groups[p.key].add(lab);
}

// ---------- UI（字幕 / 步进点 / 按钮 / 提示） ----------
const uiStyle = document.createElement("style");
uiStyle.textContent = `
.ti-sub{position:fixed;left:16px;right:16px;bottom:14px;background:var(--color-card);
  border:1px solid var(--color-border);border-radius:12px;padding:12px 16px;pointer-events:none;
  box-shadow:0 4px 18px rgba(0,0,0,.18)}
.ti-sub-head{font-size:15px;font-weight:600;color:var(--color-text)}
.ti-sub-head .ti-badge{color:var(--color-accent);margin-right:8px}
.ti-sub-narr{font-size:13px;color:var(--color-text);opacity:.92;margin-top:5px;line-height:1.55}
.ti-dots{position:fixed;top:12px;right:14px;display:flex;gap:6px}
.ti-dot{width:30px;height:30px;border-radius:50%;border:1px solid var(--color-border);
  background:var(--color-card);color:var(--color-muted);font-size:14px;cursor:pointer;padding:0}
.ti-dot.on{background:var(--color-accent);border-color:var(--color-accent);color:#fff}
.ti-btns{position:fixed;right:14px;bottom:110px;display:flex;flex-direction:column;gap:8px}
.ti-btn{border:1px solid var(--color-border);background:var(--color-card);color:var(--color-text);
  border-radius:9px;padding:7px 14px;font-size:13px;cursor:pointer}
.ti-btn:hover{border-color:var(--color-accent)}
.ti-hint{position:fixed;left:16px;top:40px;font-size:12px;color:var(--color-muted);pointer-events:none}
`;
document.head.appendChild(uiStyle);

const subHead = document.createElement("div");
subHead.className = "ti-sub-head";
const subNarr = document.createElement("div");
subNarr.className = "ti-sub-narr";
const sub = document.createElement("div");
sub.className = "ti-sub";
sub.append(subHead, subNarr);
document.body.appendChild(sub);

const dotsBox = document.createElement("div");
dotsBox.className = "ti-dots";
const dotBtns = STEPS.map((s, i) => {
  const b = document.createElement("button");
  b.className = "ti-dot";
  b.textContent = s.n;
  b.title = s.title;
  b.addEventListener("click", () => { setStep(i, true); });
  dotsBox.appendChild(b);
  return b;
});
document.body.appendChild(dotsBox);

const btns = document.createElement("div");
btns.className = "ti-btns";
const bPrev = document.createElement("button");
bPrev.className = "ti-btn"; bPrev.textContent = "← 上一步";
bPrev.addEventListener("click", () => setStep(stepIdx - 1, true));
const bNext = document.createElement("button");
bNext.className = "ti-btn"; bNext.textContent = "下一步 ▶";
bNext.addEventListener("click", () => setStep(stepIdx + 1, true));
const bExplode = document.createElement("button");
bExplode.className = "ti-btn"; bExplode.textContent = "爆炸视图 (E)";
bExplode.addEventListener("click", () => setExplode(explodeTarget === 0, true));
const bReset = document.createElement("button");
bReset.className = "ti-btn"; bReset.textContent = "↺ 重置";
bReset.addEventListener("click", () => { setExplode(false, true); setStep(0, true); });
btns.append(bPrev, bNext, bExplode, bReset);
document.body.appendChild(btns);

const hint = document.createElement("div");
hint.className = "ti-hint";
hint.textContent = "拖拽旋转 · 滚轮缩放 · 点击画面逐步讲解 · ←→ 键步进 · E 键爆炸视图";
document.body.appendChild(hint);

// ---------- 状态机 ----------
let stepIdx = 0;
let explodeT = 0, explodeTarget = 0; // 爆炸进度 0..1 与目标
let lastActivity = 0;
let needsRender = true;

function setFocus(names) {
  for (const [key, mats] of Object.entries(partMats)) {
    const on = names.includes(key);
    for (const m of mats) {
      const base = m.userData.baseOpacity ?? 1;
      m.userData.targetOpacity = on ? base : base * 0.38;
      m.userData.focused = on;
    }
  }
}
function setStep(i, fromUser) {
  stepIdx = Math.max(0, Math.min(STEPS.length - 1, i));
  const s = STEPS[stepIdx];
  bPrev.disabled = stepIdx === 0;
  bNext.disabled = stepIdx === STEPS.length - 1;
  dotBtns.forEach((b, j) => b.classList.toggle("on", j === stepIdx));
  subHead.innerHTML = `<span class="ti-badge">${s.n}</span>${s.title}`;
  subNarr.textContent = s.narr;
  setFocus(s.focus);
  needsRender = true;
  if (fromUser) lastActivity = clock.elapsedTime;
}
function setExplode(on, fromUser) {
  explodeTarget = on ? 1 : 0;
  bExplode.textContent = on ? "装配复原 (E)" : "爆炸视图 (E)";
  needsRender = true;
  if (fromUser) lastActivity = clock.elapsedTime;
}
function applyExplode(e) {
  for (const p of PARTS) {
    const g = groups[p.key];
    g.position.set(
      p.home[0] + (p.blown[0] - p.home[0]) * e,
      p.home[1] + (p.blown[1] - p.home[1]) * e,
      p.home[2] + (p.blown[2] - p.home[2]) * e,
    );
  }
}

// URL ?step=N / ?explode=1 直达（headless 确定性状态）
{
  const q = new URLSearchParams(location.search);
  const n = parseInt(q.get("step") || "1", 10);
  const i0 = Number.isFinite(n) ? Math.max(1, Math.min(STEPS.length, n)) - 1 : 0;
  setStep(i0, false);
  if (q.get("explode") === "1") { explodeT = 1; explodeTarget = 1; bExplode.textContent = "装配复原 (E)"; }
}

// ---------- 交互：拖拽旋转 / 滚轮缩放 / 点击步进 / 键盘 ----------
let dragging = false, moved = 0, px = 0, py = 0, vAz = 0, vPol = 0, downT = 0;
renderer.domElement.addEventListener("pointerdown", (e) => {
  dragging = true; moved = 0; px = e.clientX; py = e.clientY; downT = performance.now();
  lastActivity = clock.elapsedTime;
});
addEventListener("pointerup", (e) => {
  if (dragging && moved < 6 && performance.now() - downT < 400) setStep(stepIdx + 1, true);
  dragging = false;
});
addEventListener("pointermove", (e) => {
  if (!dragging) return;
  const dx = e.clientX - px, dy = e.clientY - py;
  moved += Math.abs(dx) + Math.abs(dy);
  vAz = -dx * 0.005; vPol = -dy * 0.005;
  az += vAz; pol += vPol;
  px = e.clientX; py = e.clientY;
  applyCamera();
  lastActivity = clock.elapsedTime;
  needsRender = true;
});
addEventListener("wheel", (e) => {
  radius *= e.deltaY > 0 ? 1.08 : 0.92;
  applyCamera();
  lastActivity = clock.elapsedTime;
  needsRender = true;
}, { passive: true });
addEventListener("keydown", (e) => {
  if (e.metaKey || e.ctrlKey || e.altKey) return;
  if (e.key === "ArrowRight" || e.key === " ") setStep(stepIdx + 1, true);
  else if (e.key === "ArrowLeft") setStep(stepIdx - 1, true);
  else if (e.key === "e" || e.key === "E") setExplode(explodeTarget === 0, true);
  else return;
  needsRender = true;
});

// 主题 / reduced-motion 切换：重绘标签与网格；reduced 下过渡直落
mq.addEventListener("change", (e) => {
  darkMode = e.matches;
  rebuildGrid();
  for (const l of labels) { l.draw(); l.tex.needsUpdate = true; }
  needsRender = true;
});
rmq.addEventListener("change", () => {
  reduced = rmq.matches;
  if (reduced) { explodeT = explodeTarget; }
  needsRender = true;
});

function resize() {
  const w = innerWidth, h = innerHeight;
  renderer.setSize(w, h);
  camera.aspect = w / h;
  camera.updateProjectionMatrix();
  needsRender = true;
}
addEventListener("resize", resize);
resize();

// ---------- 主循环（reduced-motion：脏标记按需渲染，无巡游无呼吸） ----------
const easeInOut = (x) => (x < 0.5 ? 4 * x * x * x : 1 - Math.pow(-2 * x + 2, 3) / 2);
const clock = new THREE.Clock();

renderer.setAnimationLoop(() => {
  const dt = Math.min(clock.getDelta(), 0.05);
  const now = clock.elapsedTime;
  let dirty = needsRender;
  needsRender = false;

  // ③ 待机巡游：8s 无输入后缓慢环绕（reduced 下禁用）
  if (!reduced && !dragging && now - lastActivity > 8) { az += dt * 0.12; applyCamera(); dirty = true; }

  // ① 爆炸过渡（0.8s easeInOut；reduced 下直落）
  if (explodeT !== explodeTarget) {
    explodeT = reduced ? explodeTarget
      : Math.max(0, Math.min(1, explodeT + (explodeTarget > explodeT ? 1 : -1) * dt / 0.8));
    applyExplode(easeInOut(explodeT));
    dirty = true;
  }

  // ② 焦点减淡过渡 + 呼吸高亮（reduced 下直落 + 静态高亮）
  let fadeBusy = false;
  const fadeK = Math.min(1, dt * 8);
  for (const mats of Object.values(partMats)) {
    for (const m of mats) {
      const tgt = m.userData.targetOpacity === undefined ? 1 : m.userData.targetOpacity;
      if (reduced) m.opacity = tgt;
      else {
        m.opacity += (tgt - m.opacity) * fadeK;
        if (Math.abs(m.opacity - tgt) > 0.002) fadeBusy = true;
        if (m.emissive) {
          const base = m.userData.focused ? 0.22 + 0.13 * Math.sin(now * 4.2) : 0.0;
          m.emissiveIntensity += (base - m.emissiveIntensity) * fadeK;
        }
      }
      if (reduced && m.emissive) m.emissiveIntensity = m.userData.focused ? 0.3 : 0.0;
    }
  }
  if (fadeBusy || (!reduced && STEPS[stepIdx].focus.length)) dirty = true;

  if (dirty) renderer.render(scene, camera);
});
