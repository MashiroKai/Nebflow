// firstUserOnboarding.js — A-P2 minimal first-run onboarding checklist for external users.
// Reuses existing `/api/onboarding/v2` state machine, `nf:open-settings-models`,
// `openCreateBotModal`, `openProfileFace` / mobile `me` page, and `getHomeUrl()`.
// Zero disturbance for returning users (model configured) or after dismissal.

import state, { uiBridge } from './state.js';
import { key } from './branding.js';
import { t } from './i18n.js';
import { authHeaders } from './flowHelpers.js';
import { getHomeUrl } from './brand.js';
import { openCreateBotModal } from './botMode.js';
import { openProfileFace } from './settingsIdentity.js';
import { EVENTS } from './events.js';

const DISMISS_SUFFIX = 'obFirstUserDismissed';
const STEP2_SUFFIX = 'obFirstUserStep2';
const STEP3_SUFFIX = 'obFirstUserStep3';

let initialized = false;
let sessionActive = false;
let configKnown = false;
let v2Status = null;
let v2FetchPromise = null;

function lsGet(suffix) {
  try { return localStorage.getItem(key(suffix)) || ''; } catch { return ''; }
}

function lsSet(suffix, val) {
  try { localStorage.setItem(key(suffix), val); } catch { /* ignore */ }
}

export function isOnboardingDismissed() {
  if (lsGet(DISMISS_SUFFIX) === '1') return true;
  if (v2Status && v2Status.state === 'done') return true;
  return false;
}

export function isModelConfigured() {
  if (state.configConfigured === true) return true;
  const providers = state.parsedConfig && state.parsedConfig.llm && state.parsedConfig.llm.providers;
  if (providers && typeof providers === 'object' && Object.keys(providers).length > 0) {
    return true;
  }
  if (v2Status && v2Status.configured === true) return true;
  return false;
}

function hasStartedChatOrBot() {
  if (lsGet(STEP2_SUFFIX) === '1') return true;
  if (document.querySelector('#chat .row.user')) return true;
  if (Array.isArray(state.sessions)) {
    const hasCustomBot = state.sessions.some(
      (s) => s && s.sessionKind === 'bot' && s.id !== 'bot-default' && !s.isDefault
    );
    if (hasCustomBot) return true;
  }
  return false;
}

function hasExploredDevicesOrSite() {
  return lsGet(STEP3_SUFFIX) === '1';
}

function shouldShowOnboarding() {
  if (isOnboardingDismissed()) return false;
  if (sessionActive) return true;
  if (!configKnown && !v2Status) return false;
  const configured = isModelConfigured();
  const pendingExplicit = v2Status && v2Status.state === 'pending';
  if (!configured || pendingExplicit) {
    sessionActive = true;
    return true;
  }
  return false;
}

export function markOnboardingStep2Done() {
  lsSet(STEP2_SUFFIX, '1');
  syncFirstUserOnboarding();
}

export function markOnboardingStep3Done() {
  lsSet(STEP3_SUFFIX, '1');
  syncFirstUserOnboarding();
}

export function noteOnboardingConfig(configured) {
  if (typeof configured === 'boolean') {
    state.configConfigured = configured;
  }
  configKnown = true;
  syncFirstUserOnboarding();
}

export function dismissFirstUserOnboarding() {
  lsSet(DISMISS_SUFFIX, '1');
  sessionActive = false;
  v2Status = { ...(v2Status || {}), state: 'done' };
  void fetch('/api/onboarding/v2/done', {
    method: 'POST',
    credentials: 'same-origin',
    headers: authHeaders(),
  }).catch(() => {});
  syncFirstUserOnboarding();
}

function buildStepEl({ stepId, index, title, desc, done, actions }) {
  const row = document.createElement('div');
  row.className = `nf-ob-step${done ? ' is-done' : ''}`;
  row.dataset.obStep = stepId;

  const indicator = document.createElement('span');
  indicator.className = 'nf-ob-step-mark';
  indicator.setAttribute('aria-hidden', 'true');
  indicator.textContent = done ? '✓' : String(index);

  const body = document.createElement('div');
  body.className = 'nf-ob-step-body';

  const titleRow = document.createElement('div');
  titleRow.className = 'nf-ob-step-title-row';

  const titleEl = document.createElement('span');
  titleEl.className = 'nf-ob-step-title';
  titleEl.textContent = title;
  titleRow.appendChild(titleEl);

  if (done) {
    const doneTag = document.createElement('span');
    doneTag.className = 'nf-ob-step-done-tag';
    doneTag.textContent = t('onboarding.doneBadge');
    titleRow.appendChild(doneTag);
  }

  const descEl = document.createElement('div');
  descEl.className = 'nf-ob-step-desc';
  descEl.textContent = desc;

  const actionsEl = document.createElement('div');
  actionsEl.className = 'nf-ob-step-actions';
  for (const act of actions) {
    actionsEl.appendChild(act);
  }

  body.append(titleRow, descEl, actionsEl);
  row.append(indicator, body);
  return row;
}

function makeActionBtn(label, actionId, primary, onClick) {
  const btn = document.createElement('button');
  btn.type = 'button';
  btn.className = `nf-ob-btn${primary ? ' is-primary' : ''}`;
  btn.dataset.obAction = actionId;
  btn.textContent = label;
  btn.addEventListener('click', onClick);
  return btn;
}

function makeActionLink(label, actionId, href, onClick) {
  const a = document.createElement('a');
  a.className = 'nf-ob-btn';
  a.dataset.obAction = actionId;
  a.href = href;
  a.target = '_blank';
  a.rel = 'noopener noreferrer';
  a.textContent = label;
  a.addEventListener('click', onClick);
  return a;
}

function buildOnboardingCard(surface) {
  const modelDone = isModelConfigured();
  const chatDone = hasStartedChatOrBot();
  const exploreDone = hasExploredDevicesOrSite();
  const doneCount = [modelDone, chatDone, exploreDone].filter(Boolean).length;

  const card = document.createElement('section');
  card.className = 'nf-ob-card';
  card.dataset.obSurface = surface;
  card.setAttribute('aria-label', t('onboarding.title'));

  const header = document.createElement('div');
  header.className = 'nf-ob-header';

  const titleGroup = document.createElement('div');
  titleGroup.className = 'nf-ob-title-group';

  const titleEl = document.createElement('h2');
  titleEl.className = 'nf-ob-title';
  titleEl.textContent = t('onboarding.title');

  const progressEl = document.createElement('span');
  progressEl.className = 'nf-ob-progress';
  progressEl.textContent = t('onboarding.progress', { done: doneCount, total: 3 });

  titleGroup.append(titleEl, progressEl);

  const closeBtn = document.createElement('button');
  closeBtn.type = 'button';
  closeBtn.className = 'nf-ob-close';
  closeBtn.dataset.obClose = '1';
  closeBtn.setAttribute('aria-label', t('onboarding.close'));
  closeBtn.title = t('onboarding.close');
  closeBtn.textContent = '×';
  closeBtn.addEventListener('click', dismissFirstUserOnboarding);

  header.append(titleGroup, closeBtn);

  const subtitle = document.createElement('p');
  subtitle.className = 'nf-ob-subtitle';
  subtitle.textContent = t('onboarding.subtitle');

  const stepsWrap = document.createElement('div');
  stepsWrap.className = 'nf-ob-steps';

  // Step 1: Model config
  const step1Btn = makeActionBtn(
    modelDone ? t('onboarding.stepModelManage') : t('onboarding.stepModelAction'),
    'model',
    !modelDone,
    () => {
      window.dispatchEvent(new CustomEvent('nf:open-settings-models'));
    }
  );
  stepsWrap.appendChild(
    buildStepEl({
      stepId: 'model',
      index: 1,
      title: t('onboarding.stepModelTitle'),
      desc: t('onboarding.stepModelDesc'),
      done: modelDone,
      actions: [step1Btn],
    })
  );

  // Step 2: Start chatting with default assistant / Create first Bot
  const startChatBtn = makeActionBtn(
    t('onboarding.stepChatStart'),
    'start-chat',
    modelDone && !chatDone,
    () => {
      markOnboardingStep2Done();
      if (document.body.classList.contains('mobile-layer')) {
        uiBridge.focusMobileChatDock?.();
      }
      const input = document.getElementById('chat-input');
      if (input instanceof HTMLElement) {
        input.focus();
      }
    }
  );
  const botBtn = makeActionBtn(
    t('onboarding.stepChatCreateBot'),
    'create-bot',
    false,
    () => {
      openCreateBotModal({
        onCreated: () => {
          markOnboardingStep2Done();
        },
      });
    }
  );
  stepsWrap.appendChild(
    buildStepEl({
      stepId: 'chat',
      index: 2,
      title: t('onboarding.stepChatTitle'),
      desc: t('onboarding.stepChatDesc'),
      done: chatDone,
      actions: [startChatBtn, botBtn],
    })
  );

  // Step 3: Device switcher & Official site
  const deviceBtn = makeActionBtn(
    t('onboarding.stepExploreDevices'),
    'devices',
    false,
    () => {
      markOnboardingStep3Done();
      if (document.body.classList.contains('mobile-layer')) {
        uiBridge.openMobileMePage?.();
      } else {
        openProfileFace();
      }
    }
  );
  const siteLink = makeActionLink(
    t('onboarding.stepExploreSite'),
    'official-site',
    getHomeUrl(),
    () => {
      markOnboardingStep3Done();
    }
  );
  stepsWrap.appendChild(
    buildStepEl({
      stepId: 'explore',
      index: 3,
      title: t('onboarding.stepExploreTitle'),
      desc: t('onboarding.stepExploreDesc'),
      done: exploreDone,
      actions: [deviceBtn, siteLink],
    })
  );

  const footer = document.createElement('div');
  footer.className = 'nf-ob-footer';
  const dismissBtn = document.createElement('button');
  dismissBtn.type = 'button';
  dismissBtn.className = 'nf-ob-dismiss';
  dismissBtn.dataset.obDismiss = '1';
  dismissBtn.textContent = t('onboarding.dismiss');
  dismissBtn.addEventListener('click', dismissFirstUserOnboarding);
  footer.appendChild(dismissBtn);

  card.append(header, subtitle, stepsWrap, footer);
  return card;
}

function syncHost(host, surface) {
  if (!(host instanceof HTMLElement)) return;
  if (!shouldShowOnboarding()) {
    host.replaceChildren();
    host.hidden = true;
    return;
  }
  host.hidden = false;
  host.replaceChildren(buildOnboardingCard(surface));
}

export function syncFirstUserOnboarding() {
  const show = shouldShowOnboarding();

  // Desktop & Mobile chat host (inside #chat)
  const chatEl = document.getElementById('chat');
  if (chatEl) {
    let chatHost = document.getElementById('nf-chat-onboarding-host');
    if (show) {
      if (!chatHost) {
        chatHost = document.createElement('div');
        chatHost.id = 'nf-chat-onboarding-host';
        chatHost.className = 'nf-ob-host nf-ob-host--chat';
      }
      if (chatHost.parentElement !== chatEl || chatEl.firstElementChild !== chatHost) {
        chatEl.prepend(chatHost);
      }
      syncHost(chatHost, 'chat');
    } else if (chatHost) {
      chatHost.remove();
    }
  }

  // Mobile messages landing host (inside .mobile-page[data-page="messages"] .mobile-page-body)
  const mobileMsgBody = document.querySelector('.mobile-page[data-page="messages"] .mobile-page-body');
  if (mobileMsgBody) {
    let mobileHost = document.getElementById('nf-mobile-onboarding-host');
    if (show) {
      if (!mobileHost) {
        mobileHost = document.createElement('div');
        mobileHost.id = 'nf-mobile-onboarding-host';
        mobileHost.className = 'nf-ob-host nf-ob-host--mobile';
      }
      if (mobileHost.parentElement !== mobileMsgBody || mobileMsgBody.firstElementChild !== mobileHost) {
        mobileMsgBody.prepend(mobileHost);
      }
      syncHost(mobileHost, 'mobile-messages');
    } else if (mobileHost) {
      mobileHost.remove();
    }
  }
}

async function fetchV2StatusOnce() {
  if (v2FetchPromise) return v2FetchPromise;
  v2FetchPromise = fetch('/api/onboarding/v2', {
    method: 'GET',
    credentials: 'same-origin',
    headers: authHeaders(),
  })
    .then((res) => (res.ok ? res.json() : null))
    .then((data) => {
      if (data && typeof data === 'object' && ('state' in data || 'configured' in data)) {
        v2Status = data;
      }
      syncFirstUserOnboarding();
      return v2Status;
    })
    .catch(() => null);
  return v2FetchPromise;
}

export function initFirstUserOnboarding() {
  if (initialized) {
    syncFirstUserOnboarding();
    return;
  }
  initialized = true;

  window.addEventListener('nf:config-updated', () => {
    syncFirstUserOnboarding();
  });
  window.addEventListener(EVENTS.BOT_LIST_CHANGED, () => {
    syncFirstUserOnboarding();
  });
  window.addEventListener('nf:locale-changed', () => {
    syncFirstUserOnboarding();
  });

  void fetchV2StatusOnce();
  syncFirstUserOnboarding();
}
