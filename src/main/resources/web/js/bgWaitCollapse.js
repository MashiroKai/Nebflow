// Collapse consecutive `Bash(bgwait ...)` tool call cards for the same `jobId`
// into a single expandable summary card in the chat stream (live + history).

function parseJsonObject(raw) {
  if (!raw) return null;
  if (typeof raw === 'object') return raw;
  if (typeof raw !== 'string') return null;
  try {
    const parsed = JSON.parse(raw);
    return parsed && typeof parsed === 'object' ? parsed : null;
  } catch {
    return null;
  }
}

export function parseBgWaitMeta(label, inputJson) {
  const inp = parseJsonObject(inputJson);
  if (inp && typeof inp.background_job_id === 'string' && inp.background_job_id.trim()) {
    if (inp.cancel_background_job === true) return null;
    const jobId = inp.background_job_id.trim();
    const timeoutMs = typeof inp.timeout === 'number' && inp.timeout > 0 ? inp.timeout : null;
    const durationSec = timeoutMs != null ? Math.round(timeoutMs / 1000) : null;
    return { jobId, durationSec };
  }
  if (typeof label === 'string') {
    const m = label.match(/^Bash\(bgwait\s+([^,\s)]+)(?:,\s*([^)]+))?\)/);
    if (m) {
      const jobId = m[1];
      const durStr = (m[2] || '').trim();
      const secMatch = durStr.match(/^(\d+(?:\.\d+)?)s$/);
      const durationSec = secMatch ? Math.round(Number(secMatch[1])) : null;
      return { jobId, durationSec };
    }
  }
  return null;
}

export function stampBgWaitRow(row, label, inputJson) {
  if (!row || !row.dataset) return null;
  const meta = parseBgWaitMeta(label, inputJson);
  if (!meta) return null;
  row.dataset.nfBgwaitJobId = meta.jobId;
  row.dataset.nfBgwaitDurationSec = meta.durationSec != null ? String(meta.durationSec) : '';
  return meta;
}

function formatDurationLabel(totalSec, hasUnknown) {
  if (totalSec <= 0) return hasUnknown ? '默认时长' : '';
  const mins = Math.floor(totalSec / 60);
  const secs = totalSec % 60;
  const base = mins > 0 ? (secs > 0 ? `${mins}m${secs}s` : `${mins}m`) : `${secs}s`;
  return hasUnknown ? `累计 ≥${base}` : `累计 ${base}`;
}

function applyGroupState(groupRow, memberRows, expanded) {
  groupRow.dataset.nfBgwaitExpanded = expanded ? '1' : '0';
  const card = groupRow.querySelector('.ds-bgwait-group-card');
  const toggleBtn = groupRow.querySelector('.ds-bgwait-group-card__toggle');
  if (card) {
    card.classList.toggle('ds-bgwait-group-card--expanded', expanded);
  }
  if (toggleBtn) {
    toggleBtn.setAttribute('aria-expanded', expanded ? 'true' : 'false');
    toggleBtn.textContent = expanded ? '收起明细 ▴' : '展开明细 ▾';
  }
  for (const m of memberRows) {
    m.classList.toggle('nf-bgwait-hidden', !expanded);
    m.classList.toggle('nf-bgwait-member-open', expanded);
    if (expanded) m.classList.remove('nf-tucked');
  }
}

function buildGroupCard(jobId, memberRows, existingGroup) {
  const groupRow = existingGroup || document.createElement('div');
  groupRow.className = 'row bgwait-group';
  groupRow.dataset.nfBgwaitGroupJobId = jobId;
  const allTucked = memberRows.every((r) => r.classList.contains('nf-tucked'));
  if (allTucked) groupRow.classList.add('nf-tucked');

  const count = memberRows.length;
  let totalSec = 0;
  let hasUnknown = false;
  for (const m of memberRows) {
    const s = Number(m.dataset.nfBgwaitDurationSec || '');
    if (Number.isFinite(s) && s > 0) totalSec += s;
    else hasUnknown = true;
  }
  const durText = formatDurationLabel(totalSec, hasUnknown);
  const summaryText = durText
    ? `Bash(bgwait ${jobId}) · 等待 ${count} 次 · ${durText}`
    : `Bash(bgwait ${jobId}) · 等待 ${count} 次`;

  const expanded = groupRow.dataset.nfBgwaitExpanded === '1';

  groupRow.innerHTML = '';
  const card = document.createElement('div');
  card.className = 'tool-card ds-tool-card ds-bgwait-group-card';

  const icon = document.createElement('span');
  icon.className = 'icon ok';
  icon.innerHTML = '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2"><circle cx="12" cy="12" r="9"/><polyline points="12 7 12 12 15 14"/></svg>';

  const content = document.createElement('div');
  content.className = 'content';

  const header = document.createElement('div');
  header.className = 'ds-bgwait-group-card__header';

  const title = document.createElement('span');
  title.className = 'ds-bgwait-group-card__title';
  title.textContent = summaryText;
  title.title = summaryText;

  const toggleBtn = document.createElement('button');
  toggleBtn.type = 'button';
  toggleBtn.className = 'ds-bgwait-group-card__toggle';

  header.appendChild(title);
  header.appendChild(toggleBtn);
  content.appendChild(header);
  card.appendChild(icon);
  card.appendChild(content);
  groupRow.appendChild(card);

  const toggle = (ev) => {
    if (ev) ev.stopPropagation();
    const nextExpanded = groupRow.dataset.nfBgwaitExpanded !== '1';
    applyGroupState(groupRow, memberRows, nextExpanded);
  };
  card.addEventListener('click', toggle);
  toggleBtn.addEventListener('click', toggle);

  applyGroupState(groupRow, memberRows, expanded);
  return groupRow;
}

/**
 * Scan direct children of `container` (and any `.history-page` inside it) and
 * collapse consecutive `.row.tool[data-nf-bgwait-job-id]` runs of length >= 2
 * into a single `.row.bgwait-group` summary card.
 */
export function collapseConsecutiveBgWaits(container) {
  if (!container || !container.children) return;

  const processScope = (scopeEl) => {
    const children = Array.from(scopeEl.children);
    // Collect runs of consecutive bgwait rows with identical jobId, skipping
    // existing .row.bgwait-group placeholders in between.
    let i = 0;
    const activeGroups = new Set();
    while (i < children.length) {
      const el = children[i];
      if (el.classList.contains('bgwait-group')) {
        i++;
        continue;
      }
      const jobId = el.classList.contains('tool') ? el.dataset.nfBgwaitJobId : '';
      if (!jobId) {
        i++;
        continue;
      }
      const run = [el];
      let j = i + 1;
      while (j < children.length) {
        const next = children[j];
        if (next.classList.contains('bgwait-group')) {
          j++;
          continue;
        }
        if (next.classList.contains('tool') && next.dataset.nfBgwaitJobId === jobId) {
          run.push(next);
          j++;
        } else {
          break;
        }
      }
      if (run.length >= 2) {
        const prev = run[0].previousElementSibling;
        const existingGroup =
          prev && prev.classList.contains('bgwait-group') && prev.dataset.nfBgwaitGroupJobId === jobId
            ? prev
            : null;
        const groupRow = buildGroupCard(jobId, run, existingGroup);
        if (!existingGroup) {
          scopeEl.insertBefore(groupRow, run[0]);
        }
        activeGroups.add(groupRow);
      } else {
        el.classList.remove('nf-bgwait-hidden', 'nf-bgwait-member-open');
      }
      i = j;
    }
    // Remove any stale .bgwait-group no longer backed by >= 2 consecutive rows.
    for (const child of Array.from(scopeEl.children)) {
      if (child.classList.contains('bgwait-group') && !activeGroups.has(child)) {
        child.remove();
      }
    }
  };

  processScope(container);
  for (const page of container.querySelectorAll(':scope > .history-page')) {
    processScope(page);
  }
}
