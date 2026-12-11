// viewers/html.js — HTML viewer (sandboxed iframe, full browser-grade rendering).
// Migrated verbatim from fileViewers.js (viewHtml + its private iframe scripts).
// Zoom (2026-09-04): the whole iframe is transformed translate+scale via the
// shared viewers/zoom.js engine (glass toolbar, ⌘±/0, clamped 0.3–3.0);
// ctrl/cmd+wheel and ⌘/ctrl key presses over the iframe reach the parent
// through zoomBridgeScript postMessage (cross-frame events don't bubble).

import { buildThemeVarsCSS, resolveLocalFiles, addSourceToggle, addElementRefToggle, addFindToggle, localLinkNavScript, bindLocalLinkBridge, imgClickScript } from './shared.js';
import { frameFindScript } from '../fileSearch.js';
import { makeReference } from '../reference.js';
import { t } from '../i18n.js';
import { enableViewerZoom } from './zoom.js';
// The unresolved-reference notice: the SAME renderer and the SAME
// `.html-card-warning` styles the chat card uses (toolfail batch, 2026-09-11).
// The Pop tool reads a local HTML file; when one of its local references cannot
// be served, the Canvas used to show a silently empty box.
import { renderCardWarnings } from '../cardRegistry.js';

/** Script injected into the iframe to listen for theme changes from the parent.
 *  When the parent switches light/dark, it posts the new CSS vars to all iframes. */
const themePropScript = `<script>
(function(){
  window.addEventListener('message',function(e){
    if(e.data&&e.data._nfThemeVars){
      var s=document.getElementById('nf-canvas-theme');
      if(!s){s=document.createElement('style');s.id='nf-canvas-theme';document.head.appendChild(s);}
      s.textContent=':root{'+e.data._nfThemeVars+'}';
    }
  });
})();
<\/script>`;

/** Script injected into the iframe to intercept # anchor clicks and scroll
 *  within the iframe instead of navigating to the parent URL.
 *
 *  2026-09-12 (canvas-preview nav parity): the OTHER half of link routing — a
 *  local-file or external link — is handled by `localLinkNavScript()` from
 *  viewers/shared.js, injected into the same srcdoc below. It lives there (not
 *  here) because the chat card renders the same kind of documents and must get
 *  the identical handler: one implementation, no drift. The two scripts do not
 *  overlap — this one only ever claims `a[href^="#"]`, the shared one returns
 *  early for `#` hrefs.
 *
 *  2026-09-20 (mdscroll r2 — same-family fix, author order 「同族面……若同实现一并
 *  修」): until now this path called `target.scrollIntoView({block:'start'})`, i.e.
 *  the same leak the markdown TOC path was fixed for — and the last one. The
 *  CSSOM View algorithm is NOT scoped to this frame's scroller: after aligning
 *  the target inside the frame it leaves the nested browsing context and aligns
 *  the FRAME ELEMENT against every scrollable box of the HOST document, each one
 *  clamped to its own residual (`overflow: hidden` boxes are scroll containers
 *  too). One in-frame hash click therefore also wrote the host: in the harness
 *  (tests/mdscroll-toc-scroll.spec.mjs R5, declared host residual, both engines,
 *  both trees) `documentElement.scrollTop` 0 → 24 with `#main` +24, and
 *  `#canvas-panel.scrollTop` 0 → 26 with `#canvas-panel` +24 (the verifier's
 *  independent probe read 0 → 28 for the panel under its own injection
 *  geometry) — in both readings the write equals THAT layer's own residual.
 *  With no host residual nothing can move, which is why the pre-r2
 *  zero-residual reading was green by construction — it could not falsify this
 *  site. The fix writes ONE container's own scrollTop, and that container is
 *  this frame's own scrolling element: same discipline as
 *  viewers/markdown.js `scrollHeadingToTop` and messages.js
 *  `revealQuoteTarget`. */
const anchorNavScript = `<script>
(function(){
  // Scroll one anchor target to the TOP of THIS frame's own scroller - and of
  // nothing else. Not Element.scrollIntoView: that algorithm also leaves the
  // frame and aligns the frame element against every scrollable box of the
  // parent document, so one in-frame hash click moved the host client too
  // (see the note above this script). document.scrollingElement is this
  // document's scroller (= documentElement); writing it cannot reach the host.
  // Same shape as the parent viewer's scrollHeadingToTop: offset = target top -
  // scrollport top, clamped to [0, residual]; 'smooth' kept.
  function scrollAnchorToTop(target){
    var scroller = document.scrollingElement || document.documentElement;
    if(!scroller) return;
    var max = Math.max(0, scroller.scrollHeight - scroller.clientHeight);
    var delta = target.getBoundingClientRect().top - scroller.getBoundingClientRect().top;
    scroller.scrollTo({ top: Math.max(0, Math.min(max, scroller.scrollTop + delta)), behavior: 'smooth' });
  }
  document.addEventListener('click', function(e) {
    var link = e.target.closest('a[href^="#"]');
    if (!link) return;
    var href = link.getAttribute('href');
    if (!href || href === '#') { e.preventDefault(); window.scrollTo(0, 0); return; }
    e.preventDefault();
    var id = href.slice(1);
    var target = document.getElementById(id);
    if (target) scrollAnchorToTop(target);
  });
})();
<\/script>`;

/** Image-click bridge for this viewer's frame.
 *
 *  2026-09-28 (card-image-zoom batch): this used to be a private constant of
 *  this module. The chat card rendered the same kind of documents but injected
 *  no producer at all, so an image inside a Card was a dead click — the author
 *  asked for the Canvas behaviour there too. The script now lives in
 *  `viewers/shared.js` (`imgClickScript()`), and both surfaces inject it: one
 *  definition, so the payload shape cannot drift between the two legs.
 *
 *  🔴 NOT behaviour-equivalent on one shape — measured (round-1 review,
 *  2026-09-28). Sharing the script also brought this frame under the shared
 *  handler's `if(e.defaultPrevented) return;` precedence guard, which the
 *  private version did not have. An `<img>` wrapped in a local-file `<a href>`
 *  is now claimed by `localLinkNavScript` (registered earlier, same capture
 *  phase) and the image handler stands down; before this batch that click
 *  emitted BOTH `_nfOpenLocalFile` (follow the link) and `_nfImagePreview`
 *  (also open the preview). Both trees read out with identical fixtures in the
 *  batch's READINGS.md; the linked shape is pinned by Z8a of
 *  tests/card-image-zoom.spec.mjs. The tightening is deliberate (one click
 *  doing two things at once), and it is the LINK that wins over a nested image.
 *  Two shapes are unaffected: a bare image opens the preview as before, and an
 *  image inside an in-page `#` anchor reads identically on both trees (nothing
 *  claims that click, so the guard never fires). The open question of which
 *  behaviour the author wants for a linked image is carried in the batch report
 *  as a pending semantic decision — it is not settled by this comment. */
const imgClickMarkup = imgClickScript();

/** wiki-graph batch (2026-10-14): dormant in-frame find script — the frame
 *  half of the fileSearch.js find bar (search / navigate / clear, results
 *  reported back via `_nfFindResult`). Same injection pattern as
 *  imgClickMarkup / refSelectScript. */
const frameFindMarkup = frameFindScript;

/** #303 B6: dormant element-select script, embedded in the srcdoc at assembly
 *  (same pattern as imgClickMarkup/anchorNavScript). Sleeps until the parent
 *  posts `_nfRefMode {on:true}`; then hover-highlight + click-to-pick +
 *  Esc-to-exit, reporting the pick back via `_nfRefPick`. targetOrigin is '*'
 *  (sandbox srcdoc origin is opaque "null" - a literal origin throws). */
const refSelectScript = `<script>
(function(){
  var active=false, styleEl=null, hoverEl=null, clearTimer=null, DOC=document;
  var RM = window.matchMedia && matchMedia('(prefers-reduced-motion: reduce)').matches;
  var CONFIRM_MS = RM ? 10 : 200;
  function ensureStyle(){
    if(styleEl) return;
    styleEl=DOC.createElement('style');
    styleEl.id='nf-ref-select-style';
    DOC.head.appendChild(styleEl);
  }
  function applyStyle(){
    ensureStyle();
    styleEl.textContent=
      'body.nf-ref-selecting,body.nf-ref-selecting *{cursor:crosshair !important;}'+
      '[data-nf-ref-hover]{outline:2px solid var(--color-primary,#07c160) !important;outline-offset:1px !important;background:color-mix(in srgb,var(--color-primary,#07c160) 8%,transparent) !important;transition:outline-width .14s ease,background-color .14s ease;}'+
      '[data-nf-ref-picked]{outline:3px solid var(--color-primary,#07c160) !important;outline-offset:1px !important;background:color-mix(in srgb,var(--color-primary,#07c160) 8%,transparent) !important;transition:outline-width .14s ease,background-color .14s ease;}';
  }
  function clearStyle(){ if(styleEl){ styleEl.remove(); styleEl=null; } }
  function clearHover(){ if(hoverEl){ hoverEl.removeAttribute('data-nf-ref-hover'); hoverEl=null; } }
  function escId(s){ return (window.CSS&&CSS.escape)?CSS.escape(s):s; }
  function nthOfType(el){
    var p=el.parentElement; if(!p) return el.tagName.toLowerCase();
    var sibs=Array.prototype.filter.call(p.children,function(c){return c.tagName===el.tagName;});
    return el.tagName.toLowerCase()+':nth-of-type('+(sibs.indexOf(el)+1)+')';
  }
  function buildSelector(el){
    if(el.id) return '#'+escId(el.id);
    var parts=[],cur=el,depth=0;
    while(cur && cur!==DOC.body && depth<8){
      parts.unshift(nthOfType(cur));
      var sel='body > '+parts.join(' > ');
      try{ if(DOC.querySelectorAll(sel).length===1) return sel; }catch(e){}
      cur=cur.parentElement; depth++;
    }
    var full=[],c=el;
    while(c && c!==DOC.documentElement){
      if(c===DOC.body){ full.unshift('body'); break; }
      full.unshift(nthOfType(c)); c=c.parentElement;
    }
    return full.join(' > ');
  }
  function extractText(el){
    var tag=el.tagName.toLowerCase();
    if(tag==='img'||tag==='canvas'||tag==='svg'||tag==='iframe'||tag==='video'||tag==='audio'||tag==='picture'){
      return el.getAttribute('alt')||el.getAttribute('aria-label')||el.getAttribute('title')||'';
    }
    return (el.innerText||'').replace(/\\s+/g,' ').trim().slice(0,4096);
  }
  function onMove(e){
    var t=e.target;
    if(t===hoverEl) return;
    clearHover();
    if(t && t.nodeType===1){ hoverEl=t; t.setAttribute('data-nf-ref-hover',''); }
  }
  function onClick(e){
    e.preventDefault(); e.stopPropagation();
    // Win over the other document-level capture listeners (img lightbox,
    // anchor scroll) registered by sibling scripts - all page interaction is
    // suspended while select mode is active.
    if(e.stopImmediatePropagation) e.stopImmediatePropagation();
    var el=e.target;
    if(!el || el.nodeType!==1) el=DOC.body;
    clearHover();
    el.setAttribute('data-nf-ref-picked','');
    var picked=el;
    setTimeout(function(){
      var r=picked.getBoundingClientRect();
      parent.postMessage({_nfRefPick:{
        selector:buildSelector(picked),
        tag:picked.tagName.toLowerCase(),
        text:extractText(picked),
        rect:{width:Math.round(r.width),height:Math.round(r.height)}
      }},'*');
      deactivate(false);
    },CONFIRM_MS);
  }
  function onKey(e){ if(e.key==='Escape') deactivate(true); }
  function activate(){
    if(active) return; active=true;
    if(clearTimer){ clearTimeout(clearTimer); clearTimer=null; }
    applyStyle();
    if(DOC.body) DOC.body.classList.add('nf-ref-selecting');
    DOC.addEventListener('mousemove',onMove,true);
    DOC.addEventListener('click',onClick,true);
    DOC.addEventListener('keydown',onKey,true);
  }
  function deactivate(notify){
    if(!active) return; active=false;
    DOC.removeEventListener('mousemove',onMove,true);
    DOC.removeEventListener('click',onClick,true);
    DOC.removeEventListener('keydown',onKey,true);
    clearHover();
    if(DOC.body) DOC.body.classList.remove('nf-ref-selecting');
    var pe=DOC.querySelector('[data-nf-ref-picked]'); if(pe) pe.removeAttribute('data-nf-ref-picked');
    clearTimer=setTimeout(clearStyle,180);
    if(notify) parent.postMessage({_nfRefExit:true},'*');
  }
  window.addEventListener('message',function(e){
    var d=e.data;
    if(d&&d._nfRefMode){ if(d._nfRefMode.on) activate(); else deactivate(false); }
  });
})();
<\/script>`;

/** Zoom bridge, injected into the srcdoc (same dormant-script pattern as the
 *  sibling scripts above): forwards ctrl/cmd+wheel — preventDefault, that
 *  combo is the viewer's zoom, plain wheel is left to the page's own
 *  scrolling — and ⌘/ctrl +/−/0 key presses to the parent as
 *  _nfZoomWheel/_nfZoomKey. Coordinates are iframe-document CSS px; the
 *  parent maps them through the current transform (zoom-to-cursor). */
const zoomBridgeScript = `<script>
(function(){
  function post(msg){ try{ parent.postMessage(msg,'*'); }catch(_){} }
  document.addEventListener('wheel',function(e){
    if(!e.ctrlKey && !e.metaKey) return;
    e.preventDefault();
    post({_nfZoomWheel:{deltaY:e.deltaY,x:e.clientX,y:e.clientY}});
  },{passive:false});
  window.addEventListener('keydown',function(e){
    if(!e.ctrlKey && !e.metaKey) return;
    if(e.key!=='='&&e.key!=='+'&&e.key!=='-'&&e.key!=='0') return;
    e.preventDefault();
    post({_nfZoomKey:{key:e.key}});
  });
})();
<\/script>`;

const selectionBridgeScript = `<script>
(function(){
  var timer=0;
  function post(msg){ try{ parent.postMessage(msg,'*'); }catch(_){} }
  function emit(){
    timer=0;
    try{
      var sel=window.getSelection();
      if(!sel||sel.rangeCount===0||sel.isCollapsed){ post({_nfCanvasSelection:null}); return; }
      var text=String(sel.toString()||'');
      if(!text.trim()){ post({_nfCanvasSelection:null}); return; }
      var range=sel.getRangeAt(0);
      var rect=range.getBoundingClientRect();
      if(!rect||(rect.width<=0&&rect.height<=0)){
        var rects=range.getClientRects();
        if(rects&&rects.length) rect=rects[0];
      }
      if(!rect||(rect.width<=0&&rect.height<=0)){ post({_nfCanvasSelection:null}); return; }
      var before=''; var after='';
      try{
        var scope=document.body||document.documentElement;
        if(scope){
          var rb=document.createRange(); rb.selectNodeContents(scope); rb.setEnd(range.startContainer,range.startOffset);
          before=rb.toString().slice(-400);
          var ra=document.createRange(); ra.selectNodeContents(scope); ra.setStart(range.endContainer,range.endOffset);
          after=ra.toString().slice(0,400);
        }
      }catch(_){}
      post({_nfCanvasSelection:{text:text,before:before,after:after,rect:{left:rect.left,top:rect.top,right:rect.right,bottom:rect.bottom,width:rect.width,height:rect.height}}});
    }catch(_){}
  }
  function schedule(delay){
    if(timer) clearTimeout(timer);
    timer=setTimeout(emit,delay);
  }
  document.addEventListener('selectionchange',function(){ schedule(45); });
  document.addEventListener('mouseup',function(){ schedule(0); });
  document.addEventListener('touchend',function(){ schedule(20); },{passive:true});
  window.addEventListener('scroll',function(){ schedule(45); },{passive:true,capture:true});
  function ensureNoteStyle(){
    if(document.getElementById('nf-cn-style')) return;
    var st=document.createElement('style'); st.id='nf-cn-style';
    st.textContent=
      'mark.nf-cn-hl{color:inherit;border-radius:4px;padding:1px 2px;cursor:pointer;-webkit-box-decoration-break:clone;box-decoration-break:clone;transition:box-shadow .18s ease;}'+
      'mark.nf-cn-hl[data-cn-color="yellow"]{background:rgba(250,204,21,.34);border-bottom:1.5px solid rgba(234,179,8,.72);}'+
      'mark.nf-cn-hl[data-cn-color="green"]{background:rgba(52,211,153,.28);border-bottom:1.5px solid rgba(16,185,129,.68);}'+
      'mark.nf-cn-hl[data-cn-color="blue"]{background:rgba(56,189,248,.28);border-bottom:1.5px solid rgba(14,165,233,.68);}'+
      'mark.nf-cn-hl[data-cn-color="pink"]{background:rgba(244,114,182,.26);border-bottom:1.5px solid rgba(236,72,153,.65);}'+
      'mark.nf-cn-hl[data-cn-color="purple"]{background:rgba(167,139,250,.28);border-bottom:1.5px solid rgba(139,92,246,.68);}'+
      '@media (prefers-color-scheme:dark){'+
      'mark.nf-cn-hl[data-cn-color="yellow"]{background:rgba(250,204,21,.22);border-bottom-color:rgba(250,204,21,.62);}'+
      'mark.nf-cn-hl[data-cn-color="green"]{background:rgba(52,211,153,.20);border-bottom-color:rgba(52,211,153,.58);}'+
      'mark.nf-cn-hl[data-cn-color="blue"]{background:rgba(56,189,248,.20);border-bottom-color:rgba(56,189,248,.58);}'+
      'mark.nf-cn-hl[data-cn-color="pink"]{background:rgba(244,114,182,.20);border-bottom-color:rgba(244,114,182,.58);}'+
      'mark.nf-cn-hl[data-cn-color="purple"]{background:rgba(167,139,250,.22);border-bottom-color:rgba(167,139,250,.62);}}'+
      'mark.nf-cn-hl.is-flash{box-shadow:0 0 0 3px rgba(59,130,246,.35);}';
    (document.head||document.documentElement).appendChild(st);
  }
  function clearMarks(){
    var marks=document.querySelectorAll('mark.nf-cn-hl');
    for(var i=0;i<marks.length;i++){
      var m=marks[i], p=m.parentNode; if(!p) continue;
      while(m.firstChild) p.insertBefore(m.firstChild,m);
      p.removeChild(m); p.normalize();
    }
  }
  function applyNotes(notes){
    ensureNoteStyle(); clearMarks();
    if(!Array.isArray(notes)||!notes.length||!document.body) return;
    for(var k=0;k<notes.length;k++){
      var item=notes[k]; var exact=item&&item.quote&&item.quote.exact;
      if(!exact) continue;
      var nodes=[]; var full='';
      var w=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT); var n;
      while((n=w.nextNode())){
        if(n.parentElement&&n.parentElement.closest('script,style,mark.nf-cn-hl')) continue;
        var v=n.nodeValue||''; if(!v) continue;
        nodes.push({node:n,start:full.length,len:v.length}); full+=v;
      }
      var idx=full.indexOf(exact);
      if(idx<0) continue;
      var prefix=(item.quote.prefix||'').slice(-24);
      if(prefix){
        var pos=0, best=-1;
        while((pos=full.indexOf(exact,pos))>=0){
          if(full.slice(Math.max(0,pos-prefix.length),pos)===prefix){ best=pos; break; }
          pos++;
        }
        if(best>=0) idx=best;
      }
      var end=idx+exact.length;
      for(var j=nodes.length-1;j>=0;j--){
        var seg=nodes[j], segEnd=seg.start+seg.len;
        if(segEnd<=idx||seg.start>=end) continue;
        var sOff=Math.max(0,idx-seg.start), eOff=Math.min(seg.len,end-seg.start);
        if(eOff<=sOff) continue;
        try{
          var r=document.createRange(); r.setStart(seg.node,sOff); r.setEnd(seg.node,eOff);
          var mk=document.createElement('mark'); mk.className='nf-cn-hl';
          mk.dataset.cnId=item.id; mk.dataset.cnColor=item.color||'yellow';
          r.surroundContents(mk);
        }catch(_){}
      }
    }
  }
  document.addEventListener('click',function(e){
    var mk=e.target&&e.target.closest&&e.target.closest('mark.nf-cn-hl');
    if(!mk) return;
    var sel=window.getSelection();
    if(sel&&!sel.isCollapsed&&String(sel.toString()||'').trim().length>1) return;
    e.stopPropagation();
    var r=mk.getBoundingClientRect();
    post({_nfNoteClick:{id:mk.dataset.cnId,rect:{left:r.left,top:r.top,right:r.right,bottom:r.bottom,width:r.width,height:r.height}}});
  });
  window.addEventListener('message',function(e){
    if(!e.data) return;
    if(e.data._nfClearSelection){ try{ window.getSelection().removeAllRanges(); }catch(_){} }
    if(Array.isArray(e.data._nfNotesSync)){ applyNotes(e.data._nfNotesSync); }
    if(e.data._nfNotesScrollTo){
      var target=document.querySelector('mark.nf-cn-hl[data-cn-id="'+String(e.data._nfNotesScrollTo).replace(/"/g,'')+'"]');
      if(target){
        target.scrollIntoView({behavior:'smooth',block:'center'});
        target.classList.add('is-flash');
        setTimeout(function(){ target.classList.remove('is-flash'); },1200);
      }
    }
  });
})();
<\/script>`;

/** Watch for system theme changes and propagate CSS vars to all Canvas HTML iframes.
 *  Initialized once on first viewHtml call. */
let _canvasThemeWatcherInit = false;

function isTransparentBg(val) {
  return !val || val === 'transparent' || val === 'rgba(0, 0, 0, 0)';
}

function syncPaneBackgroundFromFrame(pane, iframe) {
  if (!pane || !iframe) return;
  let bg = '';
  try {
    const doc = iframe.contentDocument;
    if (doc) {
      const bodyBg = doc.body ? getComputedStyle(doc.body).backgroundColor : '';
      const rootBg = doc.documentElement ? getComputedStyle(doc.documentElement).backgroundColor : '';
      if (!isTransparentBg(bodyBg)) bg = bodyBg;
      else if (!isTransparentBg(rootBg)) bg = rootBg;
    }
  } catch { /* cross-origin / opaque sandbox */ }
  if (!bg) {
    bg = 'var(--color-bg, var(--color-surface, transparent))';
  }
  pane.style.backgroundColor = bg;
}

function initCanvasThemeWatcher() {
  if (_canvasThemeWatcherInit) return;
  _canvasThemeWatcherInit = true;
  const mq = window.matchMedia('(prefers-color-scheme: dark)');
  const handler = () => {
    const css = buildThemeVarsCSS();
    if (!css) return;
    const vars = css.replace(':root{', '').replace('}', '').trim();
    // selector matches only <iframe> elements → HTMLIFrameElement at runtime.
    /** @type {NodeListOf<HTMLIFrameElement>} */
    (document.querySelectorAll('.canvas-tab-pane iframe[data-nf-canvas-html]')).forEach(iframe => {
      try {
        if (iframe.contentWindow) iframe.contentWindow.postMessage({ _nfThemeVars: vars }, '*');
      } catch (e) { /* cross-origin */ }
      const ownerPane = /** @type {HTMLElement | null} */ (iframe.closest('.canvas-tab-pane'));
      if (ownerPane) requestAnimationFrame(() => syncPaneBackgroundFromFrame(ownerPane, iframe));
    });
  };
  mq.addEventListener('change', handler);
  new MutationObserver(handler).observe(document.documentElement, { attributes: true, attributeFilter: ['data-theme', 'class'] });
}

// ── #303 B6: element-select mode state machine (tab-level, single active) ──
// One tab is in select mode at a time (mutual exclusion). The iframe-side
// dormant script does hover/pick; this parent side owns the toggle button,
// the _nfRefMode/_nfRefPick/_nfRefExit postMessage channel (payload-validated
// V1-V4), Esc, and tab switch/close cleanup.
/** @type {{ iframe: HTMLIFrameElement|null, pane: HTMLElement|null, btn: HTMLButtonElement|null, source: {url?:string,title?:string,path?:string}|null }} */
const htmlRefSel = { iframe: null, pane: null, btn: null, source: null };
let _refGlobalBound = false;

function bindRefGlobalListeners() {
  if (_refGlobalBound) return;
  _refGlobalBound = true;
  window.addEventListener('message', (e) => {
    const d = e.data;
    if (d && d._nfRefPick) {
      // V1: accept only from the iframe currently in select mode.
      if (!htmlRefSel.iframe || e.source !== htmlRefSel.iframe.contentWindow) return;
      handleRefPick(d._nfRefPick);
    } else if (d && d._nfRefExit) {
      if (htmlRefSel.iframe && e.source === htmlRefSel.iframe.contentWindow) exitSelectMode();
    }
  });
  // Esc at the parent level also exits select mode (capture so it wins).
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && htmlRefSel.iframe) { e.stopPropagation(); exitSelectMode(); }
  }, true);
  // Tab switch / close -> clean S1->S0 exit.
  document.addEventListener('canvas-tab-switched', () => {
    if (htmlRefSel.pane && !htmlRefSel.pane.classList.contains('active')) exitSelectMode();
  });
  document.addEventListener('canvas-tab-closed', () => {
    if (htmlRefSel.pane && !htmlRefSel.pane.isConnected) exitSelectMode();
  });
}

function enterSelectMode(pane, iframe, source, btn) {
  exitSelectMode();  // mutual exclusion - exit any prior select mode first
  htmlRefSel.iframe = iframe;
  htmlRefSel.pane = pane;
  htmlRefSel.source = source;
  htmlRefSel.btn = btn;
  try { iframe.contentWindow.postMessage({ _nfRefMode: { on: true } }, '*'); } catch (_) { /* dead frame */ }
}

function exitSelectMode() {
  const iframe = htmlRefSel.iframe;
  if (iframe) {
    try { iframe.contentWindow.postMessage({ _nfRefMode: { on: false } }, '*'); } catch (_) { /* dead frame */ }
  }
  if (htmlRefSel.btn) {
    htmlRefSel.btn.classList.remove('active');
    htmlRefSel.btn.setAttribute('aria-pressed', 'false');
    htmlRefSel.btn.title = t('ref.selectElement');
  }
  htmlRefSel.iframe = null;
  htmlRefSel.pane = null;
  htmlRefSel.btn = null;
  htmlRefSel.source = null;
}

function handleRefPick(p) {
  const iframe = htmlRefSel.iframe;
  // V2: selector must be a string, <=512 chars, only legal selector chars.
  const sel = p && p.selector;
  if (typeof sel !== 'string' || sel.length === 0 || sel.length > 512) { console.warn('[nf-ref] pick dropped: bad selector'); return; }
  if (!/^[A-Za-z0-9_#.\s>:()+~=[\]'",*-]+$/.test(sel)) { console.warn('[nf-ref] pick dropped: illegal selector chars'); return; }
  // V3: text truncated to 4KB. tag normalized. (V4: any failure above drops silently.)
  const text = typeof p.text === 'string' ? p.text.slice(0, 4096) : '';
  const tag = typeof p.tag === 'string' ? p.tag.toLowerCase() : '';
  // Uniqueness re-check (B6-A4) against the live iframe DOM (srcdoc same-origin).
  try {
    const doc = iframe && iframe.contentDocument;
    if (doc && doc.querySelectorAll(sel).length !== 1) { console.warn('[nf-ref] selector not unique at pick time'); }
  } catch (_) { /* cross-origin guard */ }
  const src = htmlRefSel.source || {};
  const ref = makeReference({
    refType: 'html-element',
    source: { kind: 'web', url: src.url || '', title: src.title || '', path: src.path || '' },
    anchor: { kind: 'element', selector: sel, text, tag, rect: p.rect },
  });
  exitSelectMode();
  if (!ref) return;
  // Dynamic import to avoid an html.js -> input.js static edge (cycle safety,
  // same as canvas.js showCanvasRefMenu).
  import('../input.js').then(({ appendRefToActiveView }) => appendRefToActiveView(ref));
}

/** Wire the element-select toggle onto an HTML viewer pane (srcdoc channel). */
function setupElementRefSelect(pane, iframe, ctx) {
  bindRefGlobalListeners();
  const source = {
    path: ctx.absPath || '',
    title: ctx.fileName || (ctx.absPath ? ctx.absPath.split('/').pop() : ''),
    url: '',
  };
  const btn = addElementRefToggle(pane, {
    mode: 'available',
    onToggle: (active) => {
      if (active) enterSelectMode(pane, iframe, source, btn);
      else exitSelectMode();
    },
  });
}

// ── Zoom bridge (parent side of zoomBridgeScript) ──────────────────────────
// iframe-internal wheel/keydown never bubbles to the parent document, so the
// in-frame bridge forwards ctrl/cmd+wheel and ⌘/ctrl +/−/0 via postMessage.
// One parent listener total; the sender is verified against every live HTML
// viewer iframe (same discipline as the _nfRefPick channel), then the hit
// pane's zoom controls (stashed by viewHtml on the pane) perform the zoom.
let _zoomBridgeBound = false;
function bindZoomBridge() {
  if (_zoomBridgeBound) return;
  _zoomBridgeBound = true;
  window.addEventListener('message', (e) => {
    const d = e.data;
    if (!d || (!d._nfZoomWheel && !d._nfZoomKey)) return;
    // selector matches only <iframe> elements → HTMLIFrameElement at runtime.
    const frames = /** @type {NodeListOf<HTMLIFrameElement>} */
      (document.querySelectorAll('iframe[data-nf-canvas-html]'));
    for (const iframe of frames) {
      if (!iframe.contentWindow || iframe.contentWindow !== e.source) continue;
      const pane = iframe.closest('.canvas-tab-pane');
      const ctl = pane && /** @type {any} */ (pane)._nfHtmlZoom;
      if (!ctl) break;
      const w = d._nfZoomWheel;
      if (w) {
        if (typeof w.deltaY === 'number' && isFinite(w.x) && isFinite(w.y)) {
          const p = ctl.panePoint(w.x, w.y);
          ctl.zoomBy(Math.pow(1.0015, -w.deltaY), p);
        }
      } else if (d._nfZoomKey) {
        const k = d._nfZoomKey.key;
        if (k === '0') ctl.reset();
        else if (k === '-') ctl.zoomBy(1 / 1.25, null);
        else if (k === '=' || k === '+') ctl.zoomBy(1.25, null);
      }
      break;
    }
  });
}

/** HTML viewer — full browser-grade rendering in sandboxed iframe.
 *  Mirrors Card's rendering pipeline: theme variables injected from parent,
 *  local file paths converted to /api/nf-file URLs, auth tokens added,
 *  audio/video preloading disabled, theme propagation for live dark mode.
 *
 *  Unlike Card (auto-height in chat), Canvas fills the panel height and
 *  scrolls internally — like a browser viewport.
 *
 *  2026-09-11 (C batch): async — the local-file rewrite has to await one
 *  batched ticket mint. `initCanvasThemeWatcher()` / `bindZoomBridge()` stay
 *  ABOVE the await on purpose: they are idempotent one-shot wiring, and
 *  keeping them synchronous preserves the remount ordering that the zoom
 *  engine and the theme watcher depend on. */
async function viewHtml(pane, { content, absPath, fileName, warnings }) {
  initCanvasThemeWatcher();
  bindZoomBridge();
  // Parent half of the local-link channel (idempotent, one listener per app).
  bindLocalLinkBridge();

  // Content-unchanged guard (mirrors markdown.js viewMarkdown). Focus/visibility
  // refreshes re-fetch the same file and re-render every open tab; rebuilding
  // the srcdoc iframe resets its internal scrollTop and throws the reader back
  // to the top (bug: Canvas HTML reading position lost after image preview /
  // on app switch). Same "unchanged never remounts" rule as the Monaco path in
  // canvas.js openWorkspaceItem. The guard also requires a live iframe: a
  // source-mode round trip wipes innerHTML before calling back into this
  // function, so iframe is null there and the re-render must proceed.
  // `_nfRenderForce` is the one-shot override for a remount that MUST happen
  // even though the content did not change (the navigation guard's "back to
  // document" action — the frame holds a foreign document, not this one).
  const prevIframe = pane.querySelector('iframe[data-nf-canvas-html]');
  const forceRemount = /** @type {any} */ (pane)._nfRenderForce === true;
  /** @type {any} */ (pane)._nfRenderForce = false;
  if (!forceRemount && prevIframe && /** @type {any} */ (pane)._renderedHtmlContent === content &&
      /** @type {any} */ (pane)._renderedHtmlWarnings === (warnings ? warnings.length : 0)) return;

  // Capture before rebuild: when content actually changed (external edit),
  // restore the reader's position afterwards so the refresh at worst drifts
  // but never jumps to the top. The iframe scrolls its OWN document (the
  // srcdoc html/body has overflow:auto) — read both axes from contentDocument
  // and re-apply them on the new frame's load below.
  let prevScrollTop = 0;
  let prevScrollLeft = 0;
  if (prevIframe) {
    try {
      const pd = prevIframe.contentDocument;
      if (pd) {
        prevScrollTop = pd.documentElement.scrollTop || pd.body.scrollTop || 0;
        prevScrollLeft = pd.documentElement.scrollLeft || pd.body.scrollLeft || 0;
      }
    } catch (_) { /* cross-origin guard */ }
  }

  pane.innerHTML = '';

  // Directory of the HTML file, for resolving relative paths
  const dir = absPath ? absPath.substring(0, absPath.lastIndexOf('/')) : '';

  let html = content || '<!DOCTYPE html><html><body><p style="color:#999;padding:var(--ds-space-5)">Empty HTML file</p></body></html>';

  // 1. Convert local file paths in src/href to /api/nf-file URLs (one batched
  //    ticket mint; the credential is a per-path ticket, never the token).
  html = await resolveLocalFiles(html, dir);

  // 2. Add preload="none" to audio/video (prevent mass-fetch on load)
  html = html.replace(/(<audio\b(?![^>]*\bpreload=)[^>]*)(\s*\/?>)/gi, '$1 preload="none"$2');
  html = html.replace(/(<video\b(?![^>]*\bpreload=)[^>]*)(\s*\/?>)/gi, '$1 preload="none"$2');

  // 3. Build theme CSS from parent document
  const themeCSS = buildThemeVarsCSS();
  // Container-level safe-area clearance: pane owns top/bottom clearance so
  // position:fixed/sticky headers, 100vh shells, and opaque-origin frames
  // never get overlapped by floating Canvas chrome, with zero double padding.
  pane.classList.add('canvas-viewer-safe-top', 'canvas-viewer-safe-bottom');
  pane.style.backgroundColor = 'var(--color-bg, var(--color-surface, transparent))';

  // 4. CSS overrides for graphviz SVGs: edges/labels use theme vars, not hardcoded black
  const graphvizCSS = `
  svg .edge path { stroke: var(--color-text-muted, #6b7280) !important; fill: none !important; }
  svg .edge polygon { fill: var(--color-text-muted, #6b7280) !important; stroke: none !important; }
  svg .edge text { fill: var(--color-text-muted, #6b7280) !important; }
  svg > g > polygon { fill: transparent !important; }
  `;

  // 5. Script to inline <img src="*.svg"> so CSS can override hardcoded colors
  const svgInlineScript = `<script>
  (function(){
    document.querySelectorAll('img').forEach(function(img){
      var src = img.getAttribute('src') || '';
      // 二次加载清剿批（2026-10-24）判据修正：票据化后本地面 URL =
      // /api/nf-file?path=…%2Fx.svg&ticket=… ——「.svg」落在 query **中段**（后随
      // &ticket=），旧判据 (\?|$) 只认尾/问号 ⇒ 2026-09-11 C 批票据化起本内联化
      // 对重写 URL 恒不触发（静默失效）。[?&] 恢复设计行为（主题色覆写 SVG）。
      // （注：本段处于模板字面量内——注释禁用反引号，此处以直书文本代替。）
      if (!/\\.svg([?&]|$)/i.test(src)) return;
      // 同批：内联化取字节显式吃 HTTP 缓存——img 标签刚取过同一 URL（nf-file 成功
      // 面带 private,max-age=300 + ETag），force-cache 命中即零字节往返；修前裸
      // fetch 依赖启发式，缓存窗弱时同一 SVG 双取。
      fetch(src, { cache: 'force-cache' }).then(function(r){ return r.text(); }).then(function(svgText){
        var parser = new DOMParser();
        var doc = parser.parseFromString(svgText, 'image/svg+xml');
        var svg = doc.documentElement;
        // Strip xml declarations already handled by parser
        svg.removeAttribute('width');
        svg.setAttribute('width', '100%');
        svg.removeAttribute('height');
        svg.style.maxWidth = '100%';
        svg.style.height = 'auto';
        // Copy class/size from img
        var w = img.getAttribute('width') || img.style.width;
        var h = img.getAttribute('height') || img.style.height;
        if (w) svg.setAttribute('width', w);
        if (h) svg.style.height = h;
        img.parentNode.replaceChild(svg, img);
      }).catch(function(){ /* leave img as fallback */ });
    });
  })();
  <\/script>`;

  // 6. Assemble srcdoc with base styles (transparent bg, theme-aware, scrollable)
  const srcdoc = `<!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><style>${themeCSS}${graphvizCSS}html,body{margin:0;padding:0;font-size:var(--ds-fs-title);line-height:1.5;box-sizing:border-box;word-wrap:break-word;overflow-wrap:break-word;background:var(--color-bg,var(--color-surface,white));color:var(--color-text,#1a1a1a);overflow:auto;}*,*:before,*:after{box-sizing:inherit;}svg{max-width:100%;height:auto;}img{max-width:100%;height:auto;}mark.nf-find-hit{background:rgba(255,213,0,0.45);color:inherit;}mark.nf-find-current{background:rgba(94,106,210,0.55);color:#fff;}</style></head><body>${html}${refSelectScript}${localLinkNavScript()}${frameFindMarkup()}${zoomBridgeScript}${selectionBridgeScript}${svgInlineScript}${imgClickMarkup}${anchorNavScript}${themePropScript}</body></html>`;

  const iframe = document.createElement('iframe');
  iframe.style.width = '100%';
  iframe.style.flex = '1 1 auto';
  iframe.style.minHeight = '0';
  iframe.style.border = 'none';
  iframe.style.transformOrigin = '0 0';  // zoom math assumes top-left origin (default 50% 50% would offset by (1−s)·center)
  // external-open 批（2026-11-19）·远程主动内容的 sandbox 红线：
  // 本项目 HTML 一直挂 `allow-same-origin`（工程内文档要能摸自己的 DOM/字体/
  // 同源资产）。但**公网拉来的 HTML** 走的是同一个 viewer —— 同源 + scripts
  // 等于让一个远程页在 console 的 origin 里执行脚本（读 DOM / localStorage /
  // 带 cookie 的同源 fetch）。判据 = 落盘根目录段 `external-fetch/`
  // （`ExternalOpenPolicy.StorageDirName`，服务端唯一写入点）：这类文档**去掉**
  // allow-same-origin ⇒ opaque origin：脚本照跑、表单/popup 照用、postMessage
  // 照回（targetOrigin '*' 的两向通道不受影响），但碰不到宿主。
  const externalDoc = /(^|[\/\\])external-fetch[\/\\]/.test(String(absPath || ''));
  iframe.setAttribute('sandbox', externalDoc
    ? 'allow-scripts allow-forms allow-popups'
    : 'allow-scripts allow-same-origin allow-forms allow-popups');
  iframe.setAttribute('scrolling', 'auto');
  iframe.dataset.nfCanvasHtml = '1';
  iframe.addEventListener('load', () => {
    syncPaneBackgroundFromFrame(pane, iframe);
    try {
      pane.dispatchEvent(new CustomEvent('nf-html-iframe-ready', {
        bubbles: true,
        detail: { pane, iframe },
      }));
    } catch { /* noop */ }
  });
  iframe.srcdoc = srcdoc;
  pane.appendChild(iframe);

  // Unresolved local references reported by the Pop tool (toolfail batch): list
  // them above the frame so a broken asset is never a silent blank box. This is
  // the chat card's own notice component and renderer (.html-card-warning /
  // renderCardWarnings) — nothing is re-implemented here. The notice becomes the
  // pane's first flex child, so the frame switches from height:100% to flex:1
  // (the pane is already a column flex container) and keeps its own scroll.
  const notice = renderCardWarnings(pane, iframe, warnings);
  if (notice) {
    iframe.style.height = '';
    iframe.style.flex = '1 1 auto';
    iframe.style.minHeight = '0';
  }

  // ── Zoom (shared engine; transform the whole iframe, never its DOM) ───────
  // translate+scale with origin 0 0 (same math as the image viewer): the inner
  // document keeps its own layout and native scrolling; zoom pivots are
  // pane-px points and keep the content under the cursor stationary.
  /** @type {any} */ (pane)._nfZoomDestroy?.();  // source-mode round trip: the pane element persists — drop the previous engine's pane listeners first
  const ZOOM_MIN = 0.3;
  const ZOOM_MAX = 3.0;
  let zs = 1, zx = 0, zy = 0;   // scale + translate (pane px)
  let zoomApi = null;
  const applyZoom = () => { iframe.style.transform = `translate(${zx}px, ${zy}px) scale(${zs})`; };
  /** The frame's top-left inside the pane. The transform is anchored at the
   *  frame's OWN origin, while the zoom engine reports pane-relative pivots —
   *  without this correction the cursor anchor drifts by the warning notice's
   *  height. Without a notice the offset is 0 and the math is unchanged. */
  const frameOffset = () => ({ x: iframe.offsetLeft || 0, y: iframe.offsetTop || 0 });
  const zoomApply = (next, pivot) => {
    const clamped = Math.min(ZOOM_MAX, Math.max(ZOOM_MIN, next));
    if (clamped === zs) return;
    const old = zs;
    zs = clamped;
    if (pivot) {
      // Zoom-to-cursor: keep the content point at the pivot stationary.
      const k = zs / old;
      const off = frameOffset();
      const px = pivot.x - off.x;
      const py = pivot.y - off.y;
      zx = px - (px - zx) * k;
      zy = py - (py - zy) * k;
    }
    applyZoom();
    if (zoomApi) zoomApi.setPct(zs);
  };
  const zoomReset = () => { zs = 1; zx = 0; zy = 0; applyZoom(); if (zoomApi) zoomApi.setPct(zs); };
  zoomApi = enableViewerZoom(pane, {
    min: ZOOM_MIN, max: ZOOM_MAX,
    getScale: () => zs,
    applyScale: zoomApply,
    reset: zoomReset,
    // html 面缩放条退役（bug/canvas-odd-button 2026-12-01，作者令逐字「第 4 个
    // （底色发亮的）」）：条 DOM 不挂载（split.css html 面专属三段规则同批删），
    // 滚轮/快捷键/Safari 手势缩放引擎原样保留（controls:'none'，viewers/zoom.js）。
    controls: 'none',
  });
  /** @type {any} */ (pane)._nfZoomDestroy = zoomApi.destroy;
  // Bridge-facing controls: panePoint maps iframe-document CSS px (as posted
  // by zoomBridgeScript) into pane px through the current transform.
  /** @type {any} */ (pane)._nfHtmlZoom = {
    panePoint: (x, y) => ({ x: x * zs + zx, y: y * zs + zy }),
    zoomBy: (factor, pivot) => zoomApply(zs * factor, pivot),
    reset: zoomReset,
  };

  // Restore the reader's position after a content-changed rebuild. The srcdoc
  // loads asynchronously — the scroll only exists once the new document has
  // loaded, so restore on load. Attached before the navigation-away check so a
  // legitimate preview keeps its position; a frame that navigated to the app
  // URL is replaced by the notice below regardless.
  if (prevScrollTop > 0 || prevScrollLeft > 0) {
    iframe.addEventListener('load', () => {
      try {
        const nd = iframe.contentDocument;
        if (!nd) return;
        const de = nd.documentElement;
        if (prevScrollTop > 0) { de.scrollTop = prevScrollTop; if (nd.body) nd.body.scrollTop = prevScrollTop; }
        if (prevScrollLeft > 0) { de.scrollLeft = prevScrollLeft; if (nd.body) nd.body.scrollLeft = prevScrollLeft; }
      } catch (_) { /* cross-origin guard */ }
    }, { once: true });
  }

  // ── In-frame navigation handling (narrowed 2026-09-12, retargeted) ────────
  // The criterion used to be "the frame navigated at all" — any readable
  // `location.href` other than about:srcdoc — and that destroyed the pane for a
  // proxy URL, an image and a 404 body alike, while a CROSS-ORIGIN navigation
  // (unreadable location) fell through the `catch{}` into a silent no-op that
  // left the pane showing a foreign page with its zoom engine still attached.
  // With `<a href>` routed to the Canvas tab leg (viewers/shared.js) the real
  // remaining case is what this guard was written for: a client-side router
  // (slidev etc.) navigating the frame ONTO THE APPLICATION itself, which would
  // boot a second app shell inside the pane — index.html's embedded-boot guard
  // stops the recursion, and this replaces the pane with a notice first.
  //
  // The first narrowing asked "is the pathname under /api/?" — a proxy-face
  // whitelist, i.e. the wrong KIND of question: it classifies server routes, so
  // every other route a preview can legitimately land on (/agents/**, the real
  // HTTP 200 local-file face, plus /uploads/**, /voice-models/**, /assets/**,
  // /js|/css|/vendor) still counted as an app navigation and had its pane
  // destroyed — and each new server route re-opened the same hole.
  // The question this guard actually answers is not "which route is it" but
  // "did this frame become the APPLICATION SHELL", and the shell answers that
  // itself: index.html's anti-recursion script (web/index.html:12) sets
  // `documentElement.dataset.nfEmbedded` synchronously in <head>, so the mark
  // is on the document long before this load handler runs. Readable frame →
  // decide by the marker; cross-origin (unreadable) → the catch keeps the
  // non-fatal path. No route list to maintain: a new server-side file route
  // cannot silently re-introduce this bug.
  const isAppShellFrame = (frame) => {
    try {
      return frame.contentDocument?.documentElement?.dataset?.nfEmbedded === '1';
    } catch (_) { return false; }   // cross-origin — unreadable by design
  };
  /** Re-render this viewer's own document in place (drops the foreign frame). */
  const backToDocument = () => {
    /** @type {any} */ (pane)._nfRenderForce = true;
    return viewHtml(pane, { content, absPath, fileName, warnings });
  };
  /** Keep the frame, dock a visible return bar above it. Used for every
   *  non-fatal in-frame navigation: a proxy URL / image / 404 (same-origin,
   *  readable) and a cross-origin page (unreadable). Never destroys the pane,
   *  and retires the zoom engine, which belongs to the document that is gone. */
  const showReturnBar = () => {
    if (pane.querySelector('.nf-frame-nav-bar')) return;   // idempotent — later loads land here too
    /** @type {any} */ (pane)._nfZoomDestroy?.();
    /** @type {any} */ (pane)._nfZoomDestroy = null;
    const bar = document.createElement('div');
    bar.className = 'nf-frame-nav-bar';
    bar.dataset.nfFrameNavigated = '1';
    bar.style.cssText = 'flex:none;display:flex;align-items:center;gap:var(--ds-space-inline-gap);padding:var(--ds-space-1h) var(--ds-space-3);' +
      'border-bottom:1px solid var(--color-border);background:var(--color-surface);' +
      'color:var(--color-text-muted);font-size:var(--ds-fs-hint);line-height:1.4';
    const text = document.createElement('span');
    text.textContent = 'This preview frame navigated away from the document.';
    text.style.cssText = 'flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap';
    const back = document.createElement('button');
    back.type = 'button';
    back.className = 'canvas-button glass-control nf-frame-nav-back';
    back.textContent = 'Back to document';
    back.style.cssText = 'flex:none;cursor:pointer;font-size:var(--ds-fs-hint);white-space:nowrap';
    back.addEventListener('click', () => { backToDocument(); });
    bar.append(text, back);
    pane.insertBefore(bar, iframe);
    // The frame is no longer the pane's only flex child — keep it filling the rest.
    iframe.style.height = '';
    iframe.style.flex = '1 1 auto';
    iframe.style.minHeight = '0';
  };

  iframe.addEventListener('load', () => {
    let href = null;
    try { href = iframe.contentWindow?.location?.href; } catch { /* cross-origin — unreadable by design */ }
    if (href === 'about:srcdoc') return;   // our own document: the normal case
    if (isAppShellFrame(iframe)) {
      /** @type {any} */ (pane)._nfZoomDestroy?.();  // frame navigated away — retire the zoom engine with it
      pane.innerHTML = '';
      const note = document.createElement('div');
      note.style.cssText = 'padding:var(--ds-space-8);text-align:center;color:var(--color-text-muted);font-size:var(--ds-fs-body);line-height:1.6';
      note.textContent = 'This HTML page navigated its preview frame to the application URL (client-side router). Rendering was stopped to prevent recursive nesting.';
      pane.appendChild(note);
      return;
    }
    showReturnBar();
  });

  addSourceToggle(pane, viewHtml, { content, absPath, fileName, warnings });
  // #303 B6: element-select toggle, seated left of the source toggle.
  setupElementRefSelect(pane, iframe, { absPath, fileName });
  // wiki-graph batch: in-file find toggle, seated left of the element-select
  // toggle (find searches INSIDE the frame via the injected script above).
  // 移位批（2026-10-22）：112 → 160（簇 +48 给底右 deck fab 让位）。
  // canvas 控件尺寸对齐批（2026-11-02）：钮 40→48 ⇒ 槽距 56，槽值再派生
  // 128（= 引用 72 + 48 + 8；缝 8px 不变，缩放条随 split.css 到 184）。
  addFindToggle(pane, 128);
  // Cache the rendered content for the unchanged-guard at the top. Set after
  // the pane is fully assembled; the guard also requires a live iframe, so a
  // stale marker after a navigation-away replacement is harmless (no iframe →
  // the re-render proceeds).
  /** @type {any} */ (pane)._renderedHtmlContent = content;
  /** @type {any} */ (pane)._renderedHtmlWarnings = warnings ? warnings.length : 0;
}

export default {
  name: 'html',
  label: 'HTML',
  extensions: ['.html', '.htm'],
  binary: false,
  priority: 0,
  render: viewHtml,
  /** Protocol teardown (阅读/编辑体验优化批 2026-11-01): the zoom engine owns a
   *  document-level ⌘±/0 keydown plus a module-level hovered entry — dropping the
   *  pane's listeners alone would leave the hover record behind. htmlRefSel /
   *  the search bar self-sweep on their next use (bounded, unchanged). */
  dispose: (pane) => {
    const slot = /** @type {any} */ (pane);
    if (typeof slot._nfZoomDestroy === 'function') {
      try { slot._nfZoomDestroy(); } catch { /* 引擎已卸 */ }
    }
    slot._nfZoomDestroy = null;
    slot._nfHtmlZoom = null;
    pane.classList.remove('canvas-viewer-safe-top', 'canvas-viewer-safe-bottom');
    pane.style.backgroundColor = '';
  },
};
