// standSelect.js — 全站唯一选择框组件（无箭头极简胶囊 + 分级选择，以主会话「思考 / 模型」胶囊为唯一设计真源）
import { pushLayer } from '../focusTrap.js';

/**
 * 自适应上下翻转 + 视口钳位定位（桌面与手机端共用，防裁切）。
 * @param {HTMLElement} menuEl
 * @param {HTMLElement} anchorEl
 * @param {{maxWidth?: number, minWidth?: number, align?: 'left'|'right'|'center', prefer?: 'down'|'up'}} [opts]
 */
export function placeStandPopover(menuEl, anchorEl, opts = {}) {
  const r = anchorEl.getBoundingClientRect();
  const maxW = opts.maxWidth ?? 320;
  const minW = opts.minWidth ?? Math.max(140, Math.round(r.width));
  const width = Math.min(maxW, Math.max(minW, Math.round(r.width)), window.innerWidth - 16);
  menuEl.style.minWidth = `${Math.round(Math.min(minW, window.innerWidth - 16))}px`;
  menuEl.style.width = opts.fitWidth ? `${width}px` : '';
  menuEl.style.maxWidth = `${Math.max(160, window.innerWidth - 16)}px`;

  const measuredW = menuEl.offsetWidth || width;
  let rawLeft = r.left;
  if (opts.align === 'right') rawLeft = r.right - measuredW;
  else if (opts.align === 'center') rawLeft = r.left + r.width / 2 - measuredW / 2;
  menuEl.style.left = `${Math.max(8, Math.min(Math.round(rawLeft), window.innerWidth - measuredW - 8))}px`;
  menuEl.style.bottom = 'auto';

  const gap = 6;
  const availBelow = Math.max(0, window.innerHeight - r.bottom - gap - 8);
  const availAbove = Math.max(0, r.top - gap - 8);
  const h = menuEl.offsetHeight || 200;
  const preferUp = opts.prefer === 'up';

  const openUp = preferUp
    ? (availAbove >= h || availAbove > availBelow)
    : (availBelow < h && availAbove > availBelow);

  if (openUp) {
    const top = Math.max(8, Math.round(r.top - Math.min(h, availAbove) - gap));
    menuEl.style.top = `${top}px`;
  } else {
    const top = Math.min(window.innerHeight - Math.min(h, availBelow) - 8, Math.round(r.bottom + gap));
    menuEl.style.top = `${Math.max(8, top)}px`;
  }
}

/**
 * 校验触发器是否仍在可视视口与所有可滚/裁切祖先容器的可视区域内。
 * @param {HTMLElement} triggerEl
 * @returns {boolean}
 */
function isTriggerVisibleInAncestors(triggerEl) {
  if (!triggerEl.isConnected) return false;
  const r = triggerEl.getBoundingClientRect();
  if (r.width === 0 && r.height === 0) return false;
  if (r.bottom <= 0 || r.top >= window.innerHeight || r.right <= 0 || r.left >= window.innerWidth) {
    return false;
  }
  let cur = triggerEl.parentElement;
  while (cur && cur !== document.documentElement) {
    const st = getComputedStyle(cur);
    const clipY = st.overflowY === 'auto' || st.overflowY === 'scroll' || st.overflowY === 'clip' || st.overflowY === 'hidden';
    const clipX = st.overflowX === 'auto' || st.overflowX === 'scroll' || st.overflowX === 'clip' || st.overflowX === 'hidden';
    if (clipY || clipX) {
      const ar = cur.getBoundingClientRect();
      if (clipY && (r.bottom <= ar.top || r.top >= ar.bottom)) return false;
      if (clipX && (r.right <= ar.left || r.left >= ar.right)) return false;
    }
    cur = cur.parentElement;
  }
  return true;
}

/**
 * 为浮层弹框绑定滚动跟随、视口缩放与宿主卸载自动清理（rAF 节流）。
 * @param {HTMLElement} menuEl
 * @param {HTMLElement} triggerEl
 * @param {Parameters<typeof placeStandPopover>[2]} placeOpts
 * @param {() => void} onClose
 * @returns {() => void}
 */
export function trackPopoverPosition(menuEl, triggerEl, placeOpts, onClose) {
  let rafId = 0;
  let stopped = false;

  const sync = () => {
    rafId = 0;
    if (stopped || !menuEl.isConnected || !triggerEl.isConnected) {
      if (!stopped) onClose();
      return;
    }
    if (!isTriggerVisibleInAncestors(triggerEl)) {
      onClose();
      return;
    }
    placeStandPopover(menuEl, triggerEl, placeOpts);
  };

  const schedule = () => {
    if (stopped || rafId) return;
    rafId = requestAnimationFrame(sync);
  };

  document.addEventListener('scroll', schedule, { capture: true, passive: true });
  window.addEventListener('resize', schedule, { passive: true });
  const vv = window.visualViewport;
  if (vv) {
    vv.addEventListener('resize', schedule, { passive: true });
    vv.addEventListener('scroll', schedule, { passive: true });
  }

  /** @type {ResizeObserver|null} */
  let ro = null;
  if (typeof ResizeObserver === 'function') {
    ro = new ResizeObserver(schedule);
    ro.observe(triggerEl);
    ro.observe(menuEl);
  }

  /** @type {MutationObserver|null} */
  let mo = null;
  if (typeof MutationObserver === 'function' && document.body) {
    mo = new MutationObserver(() => {
      if (!stopped && (!triggerEl.isConnected || !menuEl.isConnected)) {
        onClose();
      }
    });
    mo.observe(document.body, { childList: true, subtree: true });
  }

  return () => {
    stopped = true;
    if (rafId) {
      cancelAnimationFrame(rafId);
      rafId = 0;
    }
    document.removeEventListener('scroll', schedule, { capture: true });
    window.removeEventListener('resize', schedule);
    if (vv) {
      vv.removeEventListener('resize', schedule);
      vv.removeEventListener('scroll', schedule);
    }
    if (ro) {
      ro.disconnect();
      ro = null;
    }
    if (mo) {
      mo.disconnect();
      mo = null;
    }
  };
}

/**
 * 构建菜单选项行（与主会话 .composer-model-item 同款）。
 * @param {{value: string, label: string, desc?: string, mark?: string, selected?: boolean, disabled?: boolean, extraClass?: string}} spec
 * @returns {HTMLButtonElement}
 */
export function createStandMenuRow(spec) {
  const row = document.createElement('button');
  row.type = 'button';
  row.className = spec.extraClass ? `stand-select-item ${spec.extraClass}` : 'stand-select-item';
  row.dataset.value = spec.value;
  row.setAttribute('role', 'option');
  row.setAttribute('aria-selected', spec.selected ? 'true' : 'false');

  const body = document.createElement('span');
  body.className = 'stand-select-item-body';
  const name = document.createElement('span');
  name.className = 'stand-select-item-name';
  name.textContent = spec.label || '\u00A0';
  body.appendChild(name);
  if (spec.desc) {
    const desc = document.createElement('span');
    desc.className = 'stand-select-item-desc';
    desc.textContent = spec.desc;
    body.appendChild(desc);
  }
  row.appendChild(body);

  if (spec.mark) {
    const mark = document.createElement('span');
    mark.className = 'stand-select-item-mark';
    mark.textContent = spec.mark;
    row.appendChild(mark);
  }

  if (spec.selected && !spec.extraClass?.includes('stand-select-group-item')) {
    const check = document.createElement('span');
    check.className = 'stand-select-check';
    check.setAttribute('aria-hidden', 'true');
    check.textContent = '✓';
    row.appendChild(check);
  }

  if (spec.disabled) {
    row.disabled = true;
    row.setAttribute('aria-disabled', 'true');
  }
  return row;
}

/**
 * 统一可复用选择器（支持单选 / 多选 / 分组 / 搜索 / 清空）。
 * @param {{
 *   multiple?: boolean,
 *   searchable?: boolean,
 *   clearable?: boolean,
 *   fullWidth?: boolean,
 *   placeholder?: string,
 *   emptyText?: string,
 *   searchPlaceholder?: string,
 *   clearLabel?: string,
 *   ariaLabel?: string,
 *   className?: string,
 *   options?: Array<{value: string, label: string, desc?: string, mark?: string, disabled?: boolean, group?: string}>,
 *   value?: string | string[],
 *   disabled?: boolean,
 *   onChange?: (val: any, selected: any[]) => void,
 * }} config
 */
export function createStandSelect(config = {}) {
  const multiple = !!config.multiple;
  const searchable = !!config.searchable;
  const clearable = !!config.clearable;
  let options = Array.isArray(config.options) ? [...config.options] : [];
  let disabled = !!config.disabled;
  let searchQuery = '';
  /** @type {string|null} */
  let activeGroup = null;

  const selectedSet = new Set(
    multiple
      ? (Array.isArray(config.value) ? config.value.map(String) : [])
      : (config.value !== undefined && config.value !== null && config.value !== '' ? [String(config.value)] : [])
  );

  const wrap = document.createElement('div');
  wrap.className = ['stand-select-wrap', config.fullWidth ? 'is-full' : '', config.className || ''].filter(Boolean).join(' ');

  const trigger = document.createElement('button');
  trigger.type = 'button';
  trigger.className = 'stand-select-trigger';
  trigger.setAttribute('aria-haspopup', 'listbox');
  trigger.setAttribute('aria-expanded', 'false');
  if (multiple) trigger.setAttribute('aria-multiselectable', 'true');
  if (config.ariaLabel) trigger.setAttribute('aria-label', config.ariaLabel);
  trigger.disabled = disabled;

  if (config.prefix) {
    const prefixEl = document.createElement('span');
    prefixEl.className = 'stand-select-prefix';
    prefixEl.textContent = `${config.prefix} ·`;
    trigger.appendChild(prefixEl);
  }

  const valEl = document.createElement('span');
  valEl.className = 'stand-select-val';
  trigger.appendChild(valEl);
  wrap.appendChild(trigger);

  /** @type {HTMLElement|null} */
  let menuEl = null;
  /** @type {import('../focusTrap.js').Layer|null} */
  let menuLayer = null;
  /** @type {(() => void)|null} */
  let stopTracking = null;

  function syncFace() {
    if (!options.length && config.emptyText) {
      valEl.textContent = config.emptyText;
      trigger.classList.add('is-placeholder');
      return;
    }
    const chosen = options.filter((o) => selectedSet.has(String(o.value)));
    if (!chosen.length) {
      // Preserve selected values even if options haven't loaded yet
      if (selectedSet.size > 0) {
        valEl.textContent = [...selectedSet].join(', ');
        trigger.classList.remove('is-placeholder');
      } else {
        valEl.textContent = config.placeholder || '';
        trigger.classList.add('is-placeholder');
      }
      return;
    }
    trigger.classList.remove('is-placeholder');
    if (multiple) {
      valEl.textContent = chosen.length <= 2
        ? chosen.map((o) => o.label).join(', ')
        : `${chosen[0].label} +${chosen.length - 1}`;
    } else {
      valEl.textContent = chosen[0].label;
    }
  }

  function emitChange() {
    if (typeof config.onChange !== 'function') return;
    const chosen = options.filter((o) => selectedSet.has(String(o.value)));
    if (multiple) config.onChange([...selectedSet], chosen);
    else config.onChange([...selectedSet][0] ?? '', chosen[0] ?? null);
  }

  function bindOptionClick(row, opt, val, listEl) {
    row.addEventListener('click', (e) => {
      e.stopPropagation();
      if (opt.disabled) return;
      if (multiple) {
        if (selectedSet.has(val)) selectedSet.delete(val);
        else selectedSet.add(val);
        syncFace();
        renderList(listEl);
        emitChange();
      } else {
        selectedSet.clear();
        selectedSet.add(val);
        syncFace();
        close();
        emitChange();
        trigger.focus();
      }
    });
  }

  function renderList(listEl, placeOpts) {
    listEl.textContent = '';
    const q = searchQuery.trim().toLowerCase();
    const filtered = q
      ? options.filter((o) =>
          String(o.label || '').toLowerCase().includes(q) ||
          String(o.value || '').toLowerCase().includes(q) ||
          String(o.desc || '').toLowerCase().includes(q) ||
          String(o.group || '').toLowerCase().includes(q))
      : options;

    if (!filtered.length) {
      const empty = document.createElement('div');
      empty.className = 'stand-select-empty';
      empty.textContent = config.emptyText || '无匹配项';
      listEl.appendChild(empty);
      return;
    }

    const hasGroups = filtered.some((o) => !!o.group);
    const useCascaded = config.cascaded !== false && hasGroups && !q;

    if (useCascaded) {
      if (activeGroup !== null) {
        const groupOpts = filtered.filter((o) => (o.group || '') === activeGroup);
        const backBtn = document.createElement('button');
        backBtn.type = 'button';
        backBtn.className = 'stand-select-item stand-select-back';
        backBtn.textContent = `← ${activeGroup}`;
        backBtn.addEventListener('click', (e) => {
          e.stopPropagation();
          activeGroup = null;
          renderList(listEl, placeOpts);
          if (menuEl && placeOpts) placeStandPopover(menuEl, trigger, placeOpts);
        });
        listEl.appendChild(backBtn);

        for (const opt of groupOpts) {
          const val = String(opt.value);
          const row = createStandMenuRow({
            value: val,
            label: opt.label,
            desc: opt.desc,
            mark: opt.mark,
            selected: selectedSet.has(val),
            disabled: !!opt.disabled,
          });
          bindOptionClick(row, opt, val, listEl);
          listEl.appendChild(row);
        }
        return;
      }

      // Level 1: ungrouped top-level items + group entries
      const seenGroups = new Map();
      for (const opt of filtered) {
        const g = opt.group || '';
        if (!g) {
          const val = String(opt.value);
          const row = createStandMenuRow({
            value: val,
            label: opt.label,
            desc: opt.desc,
            mark: opt.mark,
            selected: selectedSet.has(val),
            disabled: !!opt.disabled,
          });
          bindOptionClick(row, opt, val, listEl);
          listEl.appendChild(row);
        } else {
          if (!seenGroups.has(g)) seenGroups.set(g, []);
          seenGroups.get(g).push(opt);
        }
      }
      for (const [g, gOpts] of seenGroups) {
        const selCount = gOpts.filter((o) => selectedSet.has(String(o.value))).length;
        const row = createStandMenuRow({
          value: `__group__:${g}`,
          label: g,
          mark: '\u203A',
          selected: selCount > 0,
          extraClass: 'stand-select-group-item',
        });
        row.dataset.group = g;
        row.addEventListener('click', (e) => {
          e.stopPropagation();
          activeGroup = g;
          renderList(listEl, placeOpts);
          if (menuEl && placeOpts) placeStandPopover(menuEl, trigger, placeOpts);
          const first = listEl.querySelector('.stand-select-item:not(.stand-select-back)');
          if (first instanceof HTMLElement) first.focus();
        });
        listEl.appendChild(row);
      }
      return;
    }

    let lastGroup = null;
    for (const opt of filtered) {
      const g = opt.group || '';
      if (g && g !== lastGroup) {
        lastGroup = g;
        const head = document.createElement('div');
        head.className = 'stand-select-group';
        head.textContent = g;
        listEl.appendChild(head);
      }
      const val = String(opt.value);
      const row = createStandMenuRow({
        value: val,
        label: opt.label,
        desc: opt.desc,
        mark: opt.mark,
        selected: selectedSet.has(val),
        disabled: !!opt.disabled,
      });
      bindOptionClick(row, opt, val, listEl);
      listEl.appendChild(row);
    }
  }

  function onDocOutsideCapture(e) {
    if (!menuEl) return;
    const t = e.target;
    if (!(t instanceof Node)) return;
    if (menuEl.contains(t) || trigger.contains(t)) return;
    close();
  }

  function onDocKeyCapture(e) {
    if (!menuEl) return;
    if (e.key === 'Escape') {
      e.preventDefault();
      e.stopPropagation();
      close();
      return;
    }
    if (e.key !== 'ArrowDown' && e.key !== 'ArrowUp' && e.key !== 'Home' && e.key !== 'End') return;
    const opts = [...menuEl.querySelectorAll('.stand-select-item:not(:disabled)')];
    if (!opts.length) return;
    e.preventDefault();
    const idx = opts.indexOf(document.activeElement);
    let next = 0;
    if (e.key === 'Home') next = 0;
    else if (e.key === 'End') next = opts.length - 1;
    else if (idx < 0) next = e.key === 'ArrowUp' ? opts.length - 1 : 0;
    else next = e.key === 'ArrowUp' ? (idx - 1 + opts.length) % opts.length : (idx + 1) % opts.length;
    opts[next].focus();
  }

  const onWinBlur = () => close();

  function close() {
    if (stopTracking) {
      stopTracking();
      stopTracking = null;
    }
    const l = menuLayer;
    menuLayer = null;
    if (l) l.release();
    if (menuEl) {
      menuEl.remove();
      menuEl = null;
    }
    trigger.setAttribute('aria-expanded', 'false');
    document.removeEventListener('pointerdown', onDocOutsideCapture, true);
    document.removeEventListener('click', onDocOutsideCapture, true);
    document.removeEventListener('keydown', onDocKeyCapture, true);
    window.removeEventListener('blur', onWinBlur);
  }

  function open() {
    if (disabled) return;
    close();
    searchQuery = '';
    activeGroup = null;
    menuEl = document.createElement('div');
    menuEl.className = 'stand-select-menu';
    menuEl.setAttribute('role', 'listbox');
    if (multiple) menuEl.setAttribute('aria-multiselectable', 'true');
    if (config.ariaLabel) menuEl.setAttribute('aria-label', config.ariaLabel);

    const placeOpts = {
      align: config.align || 'left',
      fitWidth: !!config.fullWidth,
      minWidth: config.minMenuWidth ?? 160,
      maxWidth: config.maxMenuWidth ?? 260,
    };
    const listEl = document.createElement('div');
    listEl.className = 'stand-select-list';

    const searchThreshold = config.searchThreshold ?? 8;
    const showSearch = searchable && options.length > searchThreshold;
    if (showSearch || (clearable && multiple)) {
      const head = document.createElement('div');
      head.className = 'stand-select-menu-head';
      if (showSearch) {
        const input = document.createElement('input');
        input.type = 'search';
        input.className = 'stand-select-search';
        input.placeholder = config.searchPlaceholder || '搜索…';
        input.addEventListener('input', () => {
          searchQuery = input.value;
          renderList(listEl, placeOpts);
          placeStandPopover(menuEl, trigger, placeOpts);
        });
        head.appendChild(input);
      }
      if (clearable && multiple) {
        const clearBtn = document.createElement('button');
        clearBtn.type = 'button';
        clearBtn.className = 'stand-select-clear';
        clearBtn.textContent = config.clearLabel || '清空';
        clearBtn.addEventListener('click', (e) => {
          e.stopPropagation();
          selectedSet.clear();
          syncFace();
          renderList(listEl, placeOpts);
          emitChange();
        });
        head.appendChild(clearBtn);
      }
      menuEl.appendChild(head);
    }

    renderList(listEl, placeOpts);
    menuEl.appendChild(listEl);
    document.body.appendChild(menuEl);
    placeStandPopover(menuEl, trigger, placeOpts);
    trigger.setAttribute('aria-expanded', 'true');

    document.addEventListener('pointerdown', onDocOutsideCapture, true);
    document.addEventListener('click', onDocOutsideCapture, true);
    document.addEventListener('keydown', onDocKeyCapture, true);
    window.addEventListener('blur', onWinBlur);
    stopTracking = trackPopoverPosition(menuEl, trigger, placeOpts, close);

    const initialFocus = menuEl.querySelector('.stand-select-search')
      || menuEl.querySelector('.stand-select-item[aria-selected="true"]')
      || menuEl.querySelector('.stand-select-item');
    menuLayer = pushLayer(menuEl, {
      initial: initialFocus,
      contain: true,
      onEscape: () => close(),
      name: 'stand-select-menu',
    });
  }

  trigger.addEventListener('click', (e) => {
    e.stopPropagation();
    if (menuEl) close();
    else open();
  });

  syncFace();

  return {
    el: wrap,
    trigger,
    getValue() {
      return multiple ? [...selectedSet] : ([...selectedSet][0] ?? '');
    },
    setValue(val) {
      selectedSet.clear();
      if (multiple) {
        if (Array.isArray(val)) for (const v of val) selectedSet.add(String(v));
      } else if (val !== undefined && val !== null && val !== '') {
        selectedSet.add(String(val));
      }
      syncFace();
      if (menuEl) {
        const listEl = menuEl.querySelector('.stand-select-list');
        if (listEl) renderList(listEl);
      }
    },
    setOptions(nextOptions) {
      options = Array.isArray(nextOptions) ? [...nextOptions] : [];
      syncFace();
      if (menuEl) {
        const listEl = menuEl.querySelector('.stand-select-list');
        if (listEl) renderList(listEl);
      }
    },
    setDisabled(nextDisabled) {
      disabled = !!nextDisabled;
      trigger.disabled = disabled;
      if (disabled) close();
    },
    open,
    close,
    destroy() {
      close();
      wrap.remove();
    },
  };
}
