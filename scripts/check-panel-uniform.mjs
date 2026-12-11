#!/usr/bin/env node
// Focused source contract: static checks do not establish rendered geometry.
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';

const root = resolve(import.meta.dirname, '..');
const read = p => readFileSync(resolve(root, p), 'utf8');
const web = 'src/main/resources/web/';
const profile = read(web + 'js/profileFace.js');
const me = read(web + 'js/mobile/meFace.js');
const sidebar = read(web + 'js/sidebar.js');
const design = read(web + 'css/design-system.css');
const model = read(web + 'js/modelPanel.js');
const neblink = read(web + 'js/neblink.js');
const activity = read(web + 'js/activityBar.js');
const modal = read(web + 'css/modal.css');
const errors = [];
const check = (condition, message) => { if (!condition) errors.push(message); };
check(/mf-me-card sp-identity/.test(me) && /mf-me-avatar-frame huge/.test(me), 'personal identity must use shared centered structure and huge avatar');
// Profile hero redesign (34290f172) intentionally enlarged profile identity hero avatars to 72px.
check(/pf-hero sp-identity/.test(profile) && (profile.match(/avatarNode\([^\n]+, 72\)/g) || []).length === 2, 'profile identities must use shared structure and 72px hero avatars');
check(/\.sp-identity\s*\{[^}]*flex-direction:\s*column;[^}]*align-items:\s*center;/s.test(design), 'shared identity column must center');
check(/ui-panel-fab-bar/.test(profile) && /createUiPillGroup/.test(profile) && /mountCornerFabs/.test(profile), 'registered profile controls must use unified pill group on desktop and corner fabs on mobile');
check(/createProfileSectionCard/.test(profile) && /createProfileDangerCard/.test(profile), 'profile cards must use shared profileCardKit section and danger cards');
check(/if \(isMobile\)/.test(profile) && /buildPanelPageHeader/.test(profile) && /profile-face-close/.test(profile), 'mobile back and desktop close must not duplicate');
for (const group of ['general', 'models', 'advanced', 'about']) check(sidebar.includes(`data-panel-group="${group}"`), `missing settings group ${group}`);
// 账户/账号栏整件退役（作者令 2026-11-18）：「设置页不得出现账户栏/账号卡」的源码级判据。
// 只判代码，不判注释（退役理由注释里保留旧选择器名以留档）⇒ 先剥注释再测。
const stripComments = (src) => src
  .replace(/\/\*[\s\S]*?\*\//g, (m) => m.replace(/[^\n]/g, ' '))
  .replace(/^(\s*)\/\/.*$/gm, '$1');
const sidebarCode = stripComments(sidebar);
const meCode = stripComments(me);
const neblinkCode = stripComments(neblink);
const messagesCode = stripComments(read(web + 'js/messages.js'));
check(!/data-panel-group="account"/.test(sidebarCode), 'settings must not render the account section');
check(!/accountCardHTML|neblinkSettingsHTML/.test(sidebarCode), 'settings must not render the account card');
// 同一判据覆盖另外两个消费面：个人主页底部重复栏 + 账号卡模块本体 + 设置页设备槽。
check(!/accountCardHTML|neblinkSettingsHTML|mf-account-card/.test(meCode), 'personal home must not mount or render the retired account bar');
check(!/export function (accountCardHTML|neblinkSettingsHTML|bindNeblinkEvents)\b/.test(neblinkCode), 'retired account-card render/bind API must stay unexported');
check(!/neblink-account-ro|neblink-login-section|neblink-switch-btn|neblink-logged-out-hint|neblink-kicked-notice/.test(neblinkCode), 'neblink.js must not emit retired account-card DOM');
check(!/settings-devices-slot|settingsDevicesHTML|mountSettingsDevices|settingsDeviceRowHTML/.test(messagesCode), 'settings device slot/cards must stay retired');
check(/settingsModelCard\(\s*(?:roleLabel\(role\)|titleText)/.test(model) && /settingsModelCard\(\s*t\('model\.smallLlm'\)/.test(model) && /settingsModelCard\(\s*t\(face\.titleKey\)/.test(model), 'role, small model and image generation must share settingsModelCard');
check(/renderSwitchGroups\(list, \{ settings: true \}\)/.test(model) && /mp-add-select mp-settings-role-model/.test(model), 'both additional settings must use full-width role controls');
check(/\.mp-settings-role-model\s*\{[^}]*width:\s*100%/s.test(modal), 'settings model controls must fill their card');
check(!/id="neblink-logout"|querySelector\('#neblink-logout'\)/.test(neblink), 'settings must not render or bind logout');
// 登录架构落地批 A（2026-12-02 作者令：控制台零登录/退出 UI）：account menu 的登出链
// `openEndSessionHandoff(false)` 整件退役，登录/登出入口只剩「跳官网个人主页」
// （officialSite.js 单点；隔离闸判据在彼处）。断言翻转为同一边的禁死键 + 跳转在场。
const activityCode = stripComments(activity);
check(!/openEndSessionHandoff|showLoginCard|reservePopup|LOCAL_FILE_CODES/.test(activityCode), 'account menu must not retain the retired logout/login-card chain');
check(/import \{ jumpOfficialProfile \} from '\.\/officialSite\.js'/.test(activityCode) && /export function openOfficialProfile/.test(activityCode), 'account menu entry must be the official-site jump (officialSite single source)');
check(/export function showLoginModal/.test(activityCode), 'mobile layer entry face (showLoginModal) must survive as the jump wrapper');
if (errors.length) {
  for (const error of errors) console.error('FAIL panel-uniform:', error);
  process.exitCode = 1;
} else console.log('PASS panel-uniform: registered identity, contact controls, five settings groups (no account bar) and shared model cards');
