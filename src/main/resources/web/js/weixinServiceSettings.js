// Weixin service settings action — isolated module, separate from scan onboarding.
import { t } from './i18n.js';
import { authHeaders } from './flowHelpers.js';

export function weixinServiceSettingsHTML() {
  return `<div class="set-actions"><button class="cfg-btn set-btn set-btn-block" id="wxsvc-stop" type="button">${t('wxsvc.stop')}</button><div id="wxsvc-status" class="set-row-hint" role="status"></div></div>`;
}

export function initWeixinServiceSettings() {
  if (document.documentElement.dataset.wxsvcBound === '1') return;
  document.documentElement.dataset.wxsvcBound = '1';
  document.addEventListener('click', async (event) => {
    const target = event.target;
    if (!(target instanceof Element) || !target.closest('#wxsvc-stop')) return;
    const button = /** @type {HTMLButtonElement} */ (target.closest('#wxsvc-stop'));
    const status = document.getElementById('wxsvc-status');
    button.disabled = true;
    if (status) status.textContent = t('wxsvc.stopping');
    try {
      const response = await fetch('/api/social/channels/weixin-ilink/service/stop', {
        method: 'POST', headers: authHeaders(),
      });
      const body = await response.json().catch(() => ({}));
      if (!response.ok) throw new Error(body.error || `HTTP ${response.status}`);
      if (status) status.textContent = t('wxsvc.stopped');
    } catch (error) {
      if (status) status.textContent = `${t('wxsvc.failed')}: ${error instanceof Error ? error.message : String(error)}`;
    } finally { button.disabled = false; }
  });
}
