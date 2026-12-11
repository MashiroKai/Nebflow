#!/usr/bin/env node
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const DEFAULT_ROOT = path.resolve(__dirname, '..');

const REGISTERED_CARDS = [
  'bot-profile',
  'bot-create',
  'friend-profile',
  'group-profile',
  'group-create',
  'user-profile',
  'project-create',
];

function stripComments(src) {
  return src.replace(
    /"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|`(?:\\.|[^`\\])*`|\/\*[\s\S]*?\*\/|\/\/[^\n]*/g,
    (m) => (m.startsWith('/') ? m.replace(/[^\n]/g, ' ') : m)
  );
}

function sliceBetween(src, startNeedle, endNeedle) {
  const start = src.indexOf(startNeedle);
  if (start < 0) return '';
  const end = endNeedle ? src.indexOf(endNeedle, start + startNeedle.length) : -1;
  return end > start ? src.slice(start, end) : src.slice(start);
}

function walkJsFiles(dir, out = []) {
  if (!fs.existsSync(dir)) return out;
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      walkJsFiles(full, out);
    } else if (entry.isFile() && /\.(?:js|mjs)$/.test(entry.name)) {
      out.push(full);
    }
  }
  return out;
}

export function runProfileCardStandardAudit(rootDir = DEFAULT_ROOT) {
  const errors = [];
  const webRoot = path.join(rootDir, 'src', 'main', 'resources', 'web');
  const specPath = path.join(rootDir, 'design-language', 'references', 'frontend', 'profile-card-standard.md');
  const kitPath = path.join(webRoot, 'js', 'components', 'profileCardKit.js');
  const settingsCssPath = path.join(webRoot, 'css', 'settingsRows.css');
  const botModePath = path.join(webRoot, 'js', 'botMode.js');
  const profileFacePath = path.join(webRoot, 'js', 'profileFace.js');

  // 1. Spec & inventory contract
  if (!fs.existsSync(specPath)) {
    errors.push('Missing design-language/references/frontend/profile-card-standard.md');
  } else {
    const spec = fs.readFileSync(specPath, 'utf8');
    for (const cardId of REGISTERED_CARDS) {
      if (!spec.includes(`\`${cardId}\``)) {
        errors.push(`profile-card-standard.md: missing registered card ID "${cardId}"`);
      }
    }
  }

  // 2. Shared helper & CSS single source
  if (!fs.existsSync(kitPath)) {
    errors.push('Missing src/main/resources/web/js/components/profileCardKit.js');
  } else {
    const kit = stripComments(fs.readFileSync(kitPath, 'utf8'));
    for (const fn of [
      'createProfileSectionCard',
      'createProfileSettingRow',
      'createProfileNavRow',
      'createProfileDangerCard',
      'openProfileSubPage',
    ]) {
      if (!new RegExp(`export\\s+function\\s+${fn}\\s*\\(`).test(kit)) {
        errors.push(`profileCardKit.js: missing export function ${fn}`);
      }
    }
  }

  if (!fs.existsSync(settingsCssPath)) {
    errors.push('Missing src/main/resources/web/css/settingsRows.css');
  } else {
    const css = fs.readFileSync(settingsCssPath, 'utf8');
    for (const sel of [
      '.profile-card-ap-shell .profile-set-card',
      '.profile-card-ap-shell .set-row.profile-card-row',
      '.profile-card-ap-shell .profile-inline-input',
      '.profile-danger-btn',
      '.profile-subpage-header',
    ]) {
      if (!css.includes(sel)) {
        errors.push(`css/settingsRows.css: missing shared profile card rule "${sel}"`);
      }
    }
    if (!/\.profile-card-ap-shell\s+\.set-row\.profile-card-row\s*\{[^}]*flex-wrap:\s*nowrap/s.test(css)) {
      errors.push('css/settingsRows.css: .profile-card-ap-shell .set-row.profile-card-row must declare flex-wrap: nowrap for desktop & 390px single-row alignment');
    }
  }

  // 3. Enforced card audits: bot-create & bot-profile
  if (!fs.existsSync(botModePath)) {
    errors.push('Missing src/main/resources/web/js/botMode.js');
  } else {
    const botSrc = stripComments(fs.readFileSync(botModePath, 'utf8'));
    const botCreateSlice = sliceBetween(botSrc, 'function openBotFormModal(', 'export function openCreateBotModal(');
    const botProfileSlice = sliceBetween(botSrc, 'export function openBotProfileModal(', 'const botListCacheKey =');

    for (const [label, slice] of [
      ['botMode.js openBotFormModal', botCreateSlice],
      ['botMode.js openBotProfileModal', botProfileSlice],
    ]) {
      if (!slice) {
        errors.push(`${label}: function body not found`);
        continue;
      }
      if (!slice.includes('profile-card-ap-shell')) {
        errors.push(`${label}: must carry .profile-card-ap-shell`);
      }
      if (!slice.includes('createProfileSectionCard') && !slice.includes('createBotSectionCard')) {
        errors.push(`${label}: must use shared profile section card helper`);
      }
      if (!slice.includes('createUiPillGroup') || !slice.includes('buildPanelPageHeader') || !slice.includes('mountCornerFabs')) {
        errors.push(`${label}: must use createUiPillGroup (desktop) + buildPanelPageHeader/mountCornerFabs (mobile)`);
      }
      for (const forbidden of [
        'bot-field-label',
        'bot-btn-primary',
        'bot-btn-secondary',
        'profile-hero-dot',
        'info-tip',
        'infoTip',
        'modelSelect',
        'thinkingMode',
        'safetyMode',
      ]) {
        if (slice.includes(forbidden)) {
          errors.push(`${label}: forbidden legacy/redundant pattern "${forbidden}" detected`);
        }
      }
      if (/\bbot-field\b/.test(slice)) {
        errors.push(`${label}: forbidden legacy .bot-field wrapper detected`);
      }
    }
  }

  // 4. Enforced card audits: friend-profile & group-profile
  if (!fs.existsSync(profileFacePath)) {
    errors.push('Missing src/main/resources/web/js/profileFace.js');
  } else {
    const pfSrc = stripComments(fs.readFileSync(profileFacePath, 'utf8'));
    for (const helper of [
      'createProfileSectionCard',
      'createProfileSettingRow',
      'createProfileNavRow',
      'createProfileDangerCard',
      'openProfileSubPage',
      'createUiPillGroup',
      'buildPanelPageHeader',
      'mountCornerFabs',
    ]) {
      if (!pfSrc.includes(helper)) {
        errors.push(`js/profileFace.js: must use shared helper "${helper}"`);
      }
    }
    if (!pfSrc.includes('profile-card-ap-shell')) {
      errors.push('js/profileFace.js: must carry .profile-card-ap-shell');
    }
    for (const forbidden of [
      'profile-hero-dot',
      'profile-sec-label',
      'pf-note',
      'pf-danger-section',
      'pf-edit-bar',
      'g2-fab',
      'info-tip',
      'infoTip',
    ]) {
      if (pfSrc.includes(forbidden)) {
        errors.push(`js/profileFace.js: forbidden legacy/redundant pattern "${forbidden}" detected`);
      }
    }
  }

  // 5. Anti-bypass scan: any data-profile-card / dataset.profileCard must be in REGISTERED_CARDS
  const jsFiles = walkJsFiles(path.join(webRoot, 'js'));
  let checkedFiles = 0;
  for (const fullPath of jsFiles) {
    checkedFiles += 1;
    const rel = path.relative(rootDir, fullPath).replace(/\\/g, '/');
    const src = stripComments(fs.readFileSync(fullPath, 'utf8'));
    for (const m of src.matchAll(/(?:dataset\.profileCard\s*=\s*|data-profile-card\s*=\s*)['"`]([^'"`]+)['"`]/g)) {
      const cardId = m[1];
      if (!REGISTERED_CARDS.includes(cardId)) {
        errors.push(`${rel}: unregistered profile card "${cardId}" — register in design-language/references/frontend/profile-card-standard.md and scripts/check-profile-card-standard.mjs`);
      }
    }
  }

  // 6. Dark/light form input contrast & color-scheme anti-regression
  const baseCssPath = path.join(webRoot, 'css', 'base.css');
  if (fs.existsSync(baseCssPath)) {
    const baseCss = fs.readFileSync(baseCssPath, 'utf8');
    if (!/html\[data-theme="dark"\]\s*\{[^}]*color-scheme:\s*dark/s.test(baseCss)) {
      errors.push('css/base.css: html[data-theme="dark"] must declare color-scheme: dark');
    }
    if (!/html\[data-theme="light"\]\s*\{[^}]*color-scheme:\s*light/s.test(baseCss)) {
      errors.push('css/base.css: html[data-theme="light"] must declare color-scheme: light');
    }
    if (!/@media\s*\(prefers-color-scheme:\s*dark\)\s*\{[^}]*:root\s*\{[^}]*color-scheme:\s*dark/s.test(baseCss)) {
      errors.push('css/base.css: @media (prefers-color-scheme: dark) :root must declare color-scheme: dark');
    }
  }

  const inputSurfaceCssPath = path.join(webRoot, 'css', 'inputSurface.css');
  if (fs.existsSync(inputSurfaceCssPath)) {
    const isCss = fs.readFileSync(inputSurfaceCssPath, 'utf8');
    if (!/\.nf-field,\s*\.nf-tag-input\s*\{[^}]*\bcolor:\s*var\(--color-text/s.test(isCss)) {
      errors.push('css/inputSurface.css: base form control rule must declare color: var(--color-text, ...)');
    }
    if (!/\.nf-field,\s*\.nf-tag-input\s*\{[^}]*\bcaret-color:\s*var\(--color-text/s.test(isCss)) {
      errors.push('css/inputSurface.css: base form control rule must declare caret-color: var(--color-text, ...)');
    }
    if (!/::placeholder/.test(isCss)) {
      errors.push('css/inputSurface.css: must define ::placeholder color rule');
    }
    if (!/:-webkit-autofill/.test(isCss) || !/-webkit-text-fill-color:\s*var\(--color-text/.test(isCss)) {
      errors.push('css/inputSurface.css: must protect :-webkit-autofill with -webkit-text-fill-color: var(--color-text, ...)');
    }
  }

  for (const relCss of ['css/inputSurface.css', 'css/botMode.css', 'css/settingsRows.css']) {
    const p = path.join(webRoot, relCss);
    if (!fs.existsSync(p)) continue;
    const raw = fs.readFileSync(p, 'utf8').replace(/\/\*[\s\S]*?\*\//g, '');
    if (/(?:^|[;{]\s*)color:\s*(?:#000\b|#000000\b|#111\b|#111111\b|#222\b|#333\b|black\b|rgb\(\s*0\s*,\s*0\s*,\s*0)/im.test(raw)) {
      errors.push(`${relCss}: hardcoded dark text color literal detected`);
    }
  }

  return { ok: errors.length === 0, errors, checkedFiles };
}

if (process.argv[1] && path.resolve(process.argv[1]) === __filename) {
  const rootArg = process.argv.find((a) => a.startsWith('--root='));
  const rootDir = rootArg ? path.resolve(rootArg.slice('--root='.length)) : DEFAULT_ROOT;
  const res = runProfileCardStandardAudit(rootDir);
  if (!res.ok) {
    console.error(`[check-profile-card-standard] FAIL (${res.errors.length} issue(s)):`);
    for (const err of res.errors) console.error(`  - ${err}`);
    process.exit(1);
  }
  console.log(`[check-profile-card-standard] OK (${res.checkedFiles} files checked, 0 violations)`);
}
