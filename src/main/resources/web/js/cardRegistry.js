// cardRegistry.js — Universal HTML card renderer for Stand
// Detects ___<AGENT>_HTML___ markers and renders HTML in sandboxed iframes.
// Theme CSS variables are injected into iframes for dark mode support.

import state from './state.js';
import { t } from './i18n.js';
import { smartScroll, isNearBottom } from './utils.js';
import { cancelSettleBottom } from './chat/settleBottom.js';
import { mintTickets, reMintAll, stripCredentialParams, nfFilePathsIn, injectTickets } from './nfTicket.js';
import {
  parseHandoffReceiptPayload,
  parseBotSelectionPayload,
  renderHandoffReceiptCard,
  renderBotSelectionCard
} from './handoffCards.js';
// Local-link routing (2026-09-12, canvas-preview nav parity). A card is a
// second surface that renders agent HTML, so it injects the SAME in-frame
// handler the Canvas HTML viewer does (viewers/shared.js) and binds the same
// parent bridge. Without it, an `<a>` in a card is a dead click: a relative
// href navigates the card frame onto the app URL (cardRegistry has no render
// guard, the frame is simply gone), and `target="_blank"` does nothing at all —
// the card sandbox has no allow-popups, so the browser swallows the popup with
// no tab, no navigation and no message.
import { localLinkNavScript, bindLocalLinkBridge, imgClickScript } from './viewers/shared.js';
// Layer identity for the phone-only card affordances (B 段 ①, 2026-12-12).
// Single source: never re-write `body.classList.contains('mobile-layer')` here
// (scripts/check-panel-unify.mjs P2 keeps the judgement in one place).
import { isMobileLayer } from './mobile/popSheet.js';

let _iframeId = 0;

/** Inject theme CSS variables from the parent document into the iframe via srcdoc.
 *  Automatically collects --color-*, --ask-*, --ds-*, --st-*, and --sapphire custom properties
 *  so new variables and AskUser card tokens are always available inside card iframes. */
function buildThemeVarsCSS() {
  const root = getComputedStyle(document.documentElement);
  const seen = new Set();
  const pairs = [];
  for (const sheet of document.styleSheets) {
    try {
      for (const rule of sheet.cssRules) {
        const styleRule = /** @type {CSSStyleRule} */ (rule);
        if (styleRule.selectorText === ':root') {
          for (const prop of styleRule.style) {
            if (
              !seen.has(prop) &&
              (prop.startsWith('--color-') ||
                prop.startsWith('--ask-') ||
                prop.startsWith('--ds-') ||
                prop.startsWith('--st-') ||
                prop === '--sapphire')
            ) {
              seen.add(prop);
              const val = root.getPropertyValue(prop).trim();
              if (val) pairs.push(`${prop}:${val}`);
            }
          }
        }
      }
    } catch (e) { /* cross-origin stylesheet, skip */ }
  }
  return pairs.length > 0 ? `:root{${pairs.join(';')}}` : '';
}

/** Extract just the CSS variable declarations from a theme CSS string.
 *  Input: ":root{--color-bg:#fff;--color-text:#000}"
 *  Output: "--color-bg:#fff;--color-text:#000" */
function extractThemeVars(themeCSS) {
  return themeCSS.replace(':root{', '').replace('}', '').trim();
}

/** Build the height reporting script to inject into srcdoc.
 *  #nf-wrap uses width:100% so all content (including SVGs with width:100%)
 *  fills the available card width and responds to window resize.
 *  Height is reported via ResizeObserver so the iframe auto-sizes vertically.
 *  Width reporting is no longer needed — the chain width:100% from chat panel
 *  → row → container → wrap → iframe → nf-wrap handles responsive sizing.
 *
 *  Measurement source: body.scrollHeight (NOT documentElement.scrollHeight).
 *  <html> is the viewport scroll container — documentElement.scrollHeight is
 *  max(viewport, content), so short content gets padded up to the iframe's
 *  default 150px viewport (empty band under the card) and the viewport leaks
 *  into every measurement. body has overflow:hidden (BFC), so it shrink-wraps
 *  its content and body.scrollHeight is the natural content height including
 *  trailing margins, independent of the viewport.
 *
 *  Runaway fuse: content whose height genuinely depends on the viewport
 *  (min-height:100vh-class layouts) has no stable auto height — height H
 *  makes the viewport H, which makes the content H+tail, which reports
 *  H+tail, forever ("card scrolls forever, never reaches its bottom").
 *  Detect the signature — consecutive uniform growth steps (constant delta,
 *  small, monotonic) — and trip: stop reporting, clamp the body to the last
 *  height and switch it to internal scrolling so the bottom edge stays
 *  reachable. The parent re-arms the fuse via _nfCardRemeasure when the card
 *  width changes (only the parent knows; any viewport-bound anchor inside
 *  the frame would itself move with the clamp). */
function findScrollableParent(el) {
  let p = el && el.parentElement;
  while (p && p !== document.body && p !== document.documentElement) {
    try {
      const oy = getComputedStyle(p).overflowY;
      if ((oy === 'auto' || oy === 'scroll' || oy === 'overlay') && p.scrollHeight > p.clientHeight + 1) {
        return p;
      }
    } catch (e) {}
    p = p.parentElement;
  }
  return document.scrollingElement || document.documentElement;
}

function buildHeightScript(id) {
  return `<script>
(function(){
  var id=${id};
  var last=0,step=0,delta=0,lastTs=0,tripped=false,wrapping=false,rafPending=false;
  var FUSE_TRIPS=8;
  function hasHScrollAncestor(el,stopAt){
    var p=el.parentElement;
    while(p&&p!==stopAt&&p!==document.body&&p!==document.documentElement){
      if(p.classList&&p.classList.contains('nf-card-hscroll')) return true;
      try{
        var cs=getComputedStyle(p);
        if(cs.overflowX==='auto'||cs.overflowX==='scroll') return true;
      }catch(e){}
      p=p.parentElement;
    }
    return false;
  }
  function wrapHScroll(el){
    if(!el||!el.parentNode) return;
    if(el.classList&&el.classList.contains('nf-card-hscroll')) return;
    var root=document.getElementById('nf-wrap')||document.body;
    if(hasHScrollAncestor(el,root)){
      var p=el.parentElement;
      while(p&&p!==root&&p!==document.body){
        try{
          var cs=getComputedStyle(p);
          if(cs.overflowX==='auto'||cs.overflowX==='scroll'){
            p.style.maxWidth='100%';
            p.style.webkitOverflowScrolling='touch';
            if(!p.style.touchAction) p.style.touchAction='pan-x pan-y';
            break;
          }
        }catch(e){}
        p=p.parentElement;
      }
      return;
    }
    var box=document.createElement('div');
    box.className='nf-card-hscroll';
    el.parentNode.insertBefore(box,el);
    box.appendChild(el);
  }
  function scanLayout(){
    if(wrapping) return;
    wrapping=true;
    try{
      var root=document.getElementById('nf-wrap')||document.body;
      if(!root) return;
      var targets=root.querySelectorAll('table,pre');
      for(var i=0;i<targets.length;i++) wrapHScroll(targets[i]);
      var maxW=root.clientWidth;
      if(maxW>0){
        var blocks=root.querySelectorAll('div,section,article,figure,blockquote,ul,ol,svg,canvas');
        for(var j=0;j<blocks.length;j++){
          var b=blocks[j];
          if(b.id==='nf-wrap'||(b.classList&&b.classList.contains('nf-card-hscroll'))) continue;
          if(hasHScrollAncestor(b,root)) continue;
          if(b.scrollWidth>maxW+2){
            var childOverflows=false;
            var ch=b.children;
            for(var k=0;k<ch.length;k++){
              if(ch[k].scrollWidth>maxW+2){childOverflows=true;break;}
            }
            if(!childOverflows) wrapHScroll(b);
          }
        }
      }
      var all=root.querySelectorAll('*');
      for(var m=0;m<all.length;m++){
        var el=all[m];
        var tag=el.tagName;
        if(tag==='TEXTAREA'||tag==='SELECT'||tag==='INPUT') continue;
        if(el.classList&&el.classList.contains('nf-card-hscroll')) continue;
        try{
          var oy=getComputedStyle(el).overflowY;
          if(oy==='auto'||oy==='scroll'){
            el.style.setProperty('overflow-y','visible','important');
            if(el.scrollHeight>el.clientHeight+2){
              el.style.setProperty('max-height','none','important');
              el.style.setProperty('height','auto','important');
            }
          }
        }catch(e){}
      }
    }finally{
      wrapping=false;
    }
  }
  function measure(){
    var wrap=document.getElementById('nf-wrap');
    var wh=wrap?Math.ceil(Math.max(wrap.scrollHeight,wrap.getBoundingClientRect().height)):0;
    var bh=document.body?document.body.scrollHeight:0;
    return Math.max(wh,bh)||document.documentElement.scrollHeight;
  }
  function send(){
    if(tripped) return;
    try{
      scanLayout();
      var h=measure();
      var now=Date.now();
      if(last>0&&h>last&&(now-lastTs)<150){
        var d=h-last;
        if(d<200&&delta>0&&Math.abs(d-delta)<=Math.max(1,0.02*delta)){
          step++;
        }else{
          step=1;
        }
        delta=d;
        if(step>=FUSE_TRIPS){
          tripped=true;
          parent.postMessage({_nfCardH:h,id:id},"*");
          parent.postMessage({_nfCardFused:true,id:id},"*");
          return;
        }
      }else{
        step=1;delta=0;
      }
      last=h;lastTs=now;
      parent.postMessage({_nfCardH:h,id:id},"*");
    }catch(e){}
  }
  function scheduleSend(){
    if(rafPending) return;
    rafPending=true;
    requestAnimationFrame(function(){
      rafPending=false;
      send();
    });
  }
  /* Exposed for the fit script (buildFitScript): a zoom/scroll change must
     re-report the height through THIS measurement — one scrollHeight reader,
     fuse included, never a second copy. */
  window.__nfCardResend=send;
  window.__nfCardScanLayout=scanLayout;
  window.addEventListener('message',function(e){
    if(e.data&&e.data._nfCardRemeasure&&e.data.id===id){
      tripped=false;last=0;step=0;delta=0;lastTs=0;
      setTimeout(send,30);
    }
    if(e.data&&e.data._nfThemeVars){
      var s=document.getElementById('nf-card-theme');
      if(!s){s=document.createElement('style');s.id='nf-card-theme';document.head.appendChild(s);}
      s.textContent=':root{'+e.data._nfThemeVars+'}';
      setTimeout(send,50);
    }
  });
  window.addEventListener('wheel',function(e){
    if(e.ctrlKey||e.metaKey) return;
    var absX=Math.abs(e.deltaX||0),absY=Math.abs(e.deltaY||0);
    if(absX>absY){
      var hs=e.target&&e.target.closest?e.target.closest('.nf-card-hscroll'):null;
      if(hs&&hs.scrollWidth>hs.clientWidth) return;
    }
    if(e.deltaY!==0){
      e.preventDefault();
      parent.postMessage({_nfCardWheel:{deltaX:e.deltaX||0,deltaY:e.deltaY,deltaMode:e.deltaMode||0},id:id},'*');
    }
  },{passive:false,capture:true});
  var tStartX=0,tStartY=0,tLastY=0,tAxis='';
  window.addEventListener('touchstart',function(e){
    if(!e.touches||e.touches.length!==1){tAxis='';return;}
    tStartX=e.touches[0].clientX;
    tStartY=e.touches[0].clientY;
    tLastY=tStartY;
    tAxis='';
    parent.postMessage({_nfCardTouch:{phase:'start'},id:id},'*');
  },{passive:true,capture:true});
  window.addEventListener('touchmove',function(e){
    if(!e.touches||e.touches.length!==1) return;
    var x=e.touches[0].clientX,y=e.touches[0].clientY;
    if(!tAxis){
      var dx=Math.abs(x-tStartX),dy=Math.abs(y-tStartY);
      if(dx>6||dy>6) tAxis=dy>=dx?'y':'x';
    }
    if(tAxis==='y'){
      var dyMove=tLastY-y;
      tLastY=y;
      if(dyMove!==0) parent.postMessage({_nfCardTouch:{phase:'move',deltaY:dyMove},id:id},'*');
    }else{
      tLastY=y;
    }
  },{passive:true,capture:true});
  new ResizeObserver(scheduleSend).observe(document.body);
  var nfWrap=document.getElementById('nf-wrap');
  if(nfWrap) new ResizeObserver(scheduleSend).observe(nfWrap);
  new MutationObserver(function(){
    if(wrapping) return;
    scheduleSend();
  }).observe(document.body,{childList:true,subtree:true,attributes:true,characterData:true});
  window.addEventListener('load',scheduleSend);
  document.addEventListener('load',function(ev){
    var tg=ev.target;
    if(tg&&(tg.tagName==='IMG'||tg.tagName==='SVG')) scheduleSend();
  },true);
  if(document.fonts&&document.fonts.ready){
    document.fonts.ready.then(scheduleSend);
  }
  send();setTimeout(send,100);setTimeout(send,500);setTimeout(send,2000);
})();
</script>`;
}

/** Build the phone-width fit script injected into srcdoc.
 *
 *  2026-12-12 (card-mobile-fit batch, author ruling ②「平台卡壳」): a Card is
 *  laid out at its desktop width and the frame clips. On a phone the card
 *  content area is only ≈313px wide, while one nowrap item inside a
 *  `grid-template-columns:1fr` column pushes the whole card's min-content width
 *  to ≈392px: `1fr` is `minmax(auto,1fr)` and a flex row's `min-width:0` children
 *  do not lower the container's outward contribution. `#nf-wrap` was
 *  `overflow-x:hidden`, so the right side was just cut — no scroll, no shrink, no
 *  hint — and the page viewport is `user-scalable=no`, so the reader cannot
 *  rescue it either.
 *
 *  The srcdoc fallback CSS (`:where(#nf-wrap *){min-width:0}`, zero specificity
 *  so the existing `.nf-card-hscroll` table/pre rules still win) removes the
 *  min-content floor for that whole class of cards. What it cannot fix is content
 *  that is genuinely wide — a fixed-size phone mockup, an unwrappable 6-column
 *  table the per-element `.nf-card-hscroll` wrapping (commit 034851c6d) does not
 *  own. This script measures the *unreachable* overflow that remains and either
 *    · shrinks the card with `zoom` — layout-native scaling, so the height report
 *      and the text stay honest — down to a 0.8 floor (below that the type is no
 *      longer readable and scrolling is the better answer), or
 *    · turns `#nf-wrap` into an honest horizontal scroller,
 *  then tells the parent (`_nfCardWide`) so the card shell can show the swipe
 *  hint. Same report shape as `_nfCardH` / `_nfCardFused`: one producer, one
 *  payload.
 *
 *  Deliberately NOT in this batch: `-webkit-text-size-adjust`. The 1.25x text
 *  cluster in the author's screenshot looks like iOS text autosizing, but one
 *  screenshot is not evidence, and pinning the property off would disable
 *  autosizing on every card. Registered as a real-device follow-up instead. */
function buildFitScript(id) {
  return `<script>
(function(){
  var id=${id}, FLOOR=0.8;
  // Relief cost thresholds (B 段 ③): the relief may buy the fit with at most
  // 3 new clipped boxes and at most 99px of newly lost content; past either
  // bound the card is genuinely wide and the whole-card swipe is the honest
  // answer (zoom stays available at k>=0.8 when it adds no clipping of its own).
  var CLIP_ELEMS=4, CLIP_SUM=100;
  var timer=0, running=false, reported=null;
  function wrapEl(){ return document.getElementById('nf-wrap'); }
  function round3(n){ return Math.round(n*1000)/1000; }
  function absRight(el, cs){
    var r=el.getBoundingClientRect();
    // An element that clips or scrolls its own content is bounded by its box:
    // its scrollWidth is NOT lost width (a nowrap line with overflow:hidden has
    // scrollWidth much wider than clientWidth by design, and so does every
    // .nf-card-hscroll — counting it reported phantom overflow on cards whose
    // content was fully reachable).
    var own=cs?cs.overflowX:'';
    if(own==='hidden'||own==='clip'||own==='auto'||own==='scroll') return r.right;
    var ow=el.offsetWidth;
    if(ow>0){ var z=r.width/ow; return Math.max(r.right, r.left+el.scrollWidth*z); }
    return r.right;
  }
  function measure(){
    var wrap=wrapEl();
    // The clipping boundary is #nf-wrap's own RIGHT EDGE, not the frame viewport
    // and not a width: the wrap is overflow-x:hidden and width:100% of body, and
    // card CSS routinely pads body (body{padding:22px} — the same 22px the
    // diagnosis saw), so the wrap sits inset from the frame and everything past
    // its edge is clipped by it however much frame width is left over.
    // Both numbers are in VISUAL coordinates: clientWidth/offsetWidth are
    // reported in the element's own zoomed space (with zoom:0.9 a 269px wrap
    // reports 299) while getBoundingClientRect is visual, so the width is
    // converted by the element's own zoom factor before it is added to left.
    var avail=1, edge=0;
    if(wrap){
      var wr=wrap.getBoundingClientRect(), ww=wrap.offsetWidth;
      var wz=ww>0?wr.width/ww:1;
      avail=wrap.clientWidth*wz;
      edge=wr.left+avail;
    }
    if(!(avail>0)){ avail=document.documentElement.clientWidth||1; edge=avail; }
    var mx=0, worst='';
    var cache=new Map();
    var list=document.body.querySelectorAll('*');
    for(var i=0;i<list.length;i++){
      var el=list[i];
      if(el===wrap) continue;
      var tag=el.tagName;
      if(tag==='SCRIPT'||tag==='STYLE'||tag==='LINK'||tag==='META') continue;
      var clipped=false, p=el.parentElement;
      while(p&&p!==document.body&&p!==wrap){
        var ox=cache.get(p);
        if(ox===undefined){ ox=getComputedStyle(p).overflowX; cache.set(p,ox); }
        if(ox==='hidden'||ox==='clip'||ox==='auto'||ox==='scroll'){ clipped=true; break; }
        p=p.parentElement;
      }
      if(clipped) continue;
      var box=el.getBoundingClientRect();
      if(box.width===0&&box.height===0) continue;
      var own=cache.get(el);
      if(own===undefined){ own=getComputedStyle(el).overflowX; cache.set(el,own); }
      var rt=absRight(el,{overflowX:own});
      if(rt-edge>mx){ mx=rt-edge; worst=(tag||'').toLowerCase(); }
    }
    return {over:Math.round(mx), avail:avail, edge:edge, worst:worst};
  }
  // The min-content relief (min-width:0 on descendants) is a REMEDY, not a
  // default: applied unconditionally it also squeezes content that has room to
  // spare — on a 718px desktop card it crushed the fixed-width mockups inside a
  // documentation card (found by the before/after screenshot comparison, not by
  // any numeric probe). So the fit turns it on only after measuring that the
  // card does not fit, and turns it off again whenever it is not needed.
  function setNarrow(on){
    var w=wrapEl(); if(!w||!w.classList) return;
    if(on) w.classList.add('nf-narrow');
    else w.classList.remove('nf-narrow');
  }
  /* In-box clipping census (B 段 ③, 2026-12-12): elements that the card itself
     clips — their own overflow-x is hidden/clip (so the reader cannot scroll to
     what is lost), they carry no ellipsis (an ellipsis is the author saying "I
     meant to cut this"), and their content is wider than the box. The min-width
     relief fits a card by narrowing its children; when it narrows one into a
     clipped box, the card "fits" by hiding content — which is exactly the defect
     this batch exists to remove, only smaller. So the relief is judged by this
     census, not by the fit number alone: CanvasDiff (20261201_180756) fitted at
     relief cost 4 -> 16 clipped boxes, div.dl.ins each losing 211px. */
  function clipStats(){
    var wrap=wrapEl();
    if(!wrap||!wrap.querySelectorAll) return {n:0,sum:0};
    var n=0,sum=0,list=wrap.querySelectorAll('*');
    for(var i=0;i<list.length;i++){
      var el=list[i];
      if(el.clientWidth<=0) continue;
      var lost=el.scrollWidth-el.clientWidth;
      if(lost<=1) continue;
      var cs=getComputedStyle(el);
      var ox=cs.overflowX;
      if(ox!=='hidden'&&ox!=='clip') continue;
      if(cs.textOverflow==='ellipsis') continue;
      n++; sum+=lost;
    }
    return {n:n,sum:sum};
  }
  /* Is the current state's clipping worse than the state recorded in 'base'? */
  function clipWorseThan(base){
    var now=clipStats();
    return (now.n-base.n)>=CLIP_ELEMS||(now.sum-base.sum)>=CLIP_SUM;
  }
  function anyInnerScroller(){
    var wrap=wrapEl();
    if(!wrap||!wrap.querySelectorAll) return false;
    var list=wrap.querySelectorAll('.nf-card-hscroll');
    for(var i=0;i<list.length;i++){
      if(list[i].scrollWidth>list[i].clientWidth+1) return true;
    }
    return false;
  }
  function setState(mode, zoom){
    var w=wrapEl(); if(!w) return;
    var z=(mode==='zoom'&&zoom<1)?String(zoom):'';
    var ox=(mode==='scroll')?'auto':'hidden';
    var oy=(mode==='scroll')?'hidden':'';
    if((w.style.zoom||'')!==z) w.style.zoom=z;
    if((w.style.overflowX||'')!==ox) w.style.overflowX=ox;
    if((w.style.overflowY||'')!==oy) w.style.overflowY=oy;
  }
  function report(wide){
    if(wide===reported) return;
    reported=wide;
    parent.postMessage({_nfCardWide:wide,id:id},'*');
  }
  function fit(){
    if(running) return;
    var w=wrapEl(); if(!w) return;
    running=true;
    try{
      if(typeof window.__nfCardScanLayout==='function') window.__nfCardScanLayout();
      // Always measure from the canonical state (no zoom, no scroll, no
      // min-width relief): the same input must produce the same output,
      // otherwise zoom/scroll/relief would feed each other (a relieved or
      // scrolled card measures as fitting, the fit would then undo it, forever).
      w.style.zoom=''; w.style.overflowX='hidden'; w.style.overflowY='';
      setNarrow(false);
      var probe=measure();
      var baseClip=clipStats();
      var mode='none', zoom=1;
      if(probe.over>1){
        // Step 1 — remove the min-content floor so one long non-wrapping item
        // stops widening the whole card. Most overflowing cards stop here.
        setNarrow(true);
        var relieved=measure();
        if(clipWorseThan(baseClip)){
          // The relief fitted the card by clipping more of its content: reject
          // it here (B 段 ③) so the swipe/zoom ladder decides instead of
          // silently trading a visible overflow for an invisible one.
          setNarrow(false);
          probe=measure();
          baseClip=clipStats();
        }else{
          probe=relieved;
        }
      }
      if(probe.over>1){
        var vw=probe.avail>0?probe.avail:1;
        var k=vw/(vw+probe.over);
        var canZoom=!!(window.CSS&&window.CSS.supports&&window.CSS.supports('zoom','0.8'));
        if(canZoom&&k>=FLOOR){
          zoom=round3(k);
          w.style.zoom=String(zoom);
          // Re-measure: the reflow of a smaller card changes how much is still
          // unreachable, so a single computed ratio is not the answer.
          for(var i=0;i<3;i++){
            var again=measure();
            if(again.over<=1) break;
            var k2=vw/(vw+again.over);
            var next=round3(zoom*k2);
            // Clamp at the floor rather than abandoning the shrink: 313/(313+77)
            // lands exactly at 0.8 and a 1px rounding error would otherwise
            // throw a readable card into full-width scrolling.
            if(next<FLOOR) next=FLOOR;
            if(next===zoom) break;
            zoom=next;
            w.style.zoom=String(zoom);
          }
          // Zoom is only usable when it adds no clipping of its own (B 段 ③):
          // proportionality is the theory, a measured census is the evidence.
          if(measure().over<=1 && !clipWorseThan(baseClip)){ mode='zoom'; } else { mode='scroll'; zoom=1; }
        }else{
          mode='scroll';
        }
      }
      // A horizontal scroller keeps the content at its natural width: squeezing
      // it first would both shrink the type and make the swipe unnecessary.
      if(mode==='scroll') setNarrow(false);
      w.style.zoom='';
      setState(mode,zoom);
      if(typeof window.__nfCardResend==='function') window.__nfCardResend();
      report(mode==='scroll'||anyInnerScroller());
    }catch(e){}
    running=false;
  }
  function schedule(){
    if(timer) return;
    timer=setTimeout(function(){timer=0;fit();},80);
  }
  window.addEventListener('resize',schedule);
  window.addEventListener('load',schedule);
  window.addEventListener('message',function(e){
    if(e.data&&e.data._nfCardRemeasure&&e.data.id===id) schedule();
  });
  if(document.fonts&&document.fonts.ready&&document.fonts.ready.then){
    document.fonts.ready.then(schedule,function(){});
  }
  if(typeof ResizeObserver==='function'){
    try{ new ResizeObserver(schedule).observe(document.body); }catch(e){}
  }
  setTimeout(fit,0);setTimeout(fit,120);setTimeout(fit,600);setTimeout(fit,1800);
})();
</script>`;
}

/** Track which iframes have received their first height measurement. */
const _firstHeightDone = new Set();

/** Listen for height, wheel, and touch passthrough messages from card iframes. */
window.addEventListener('message', (e) => {
  if (e.data && e.data._nfCardWheel) {
    const iframe = /** @type {HTMLIFrameElement|null} */ (document.querySelector(`iframe[data-nf-card-id="${e.data.id}"]`));
    if (iframe) {
      const scroller = findScrollableParent(iframe);
      if (scroller) {
        cancelSettleBottom(scroller);
        const { deltaY, deltaMode } = e.data._nfCardWheel;
        const dy = deltaMode === 1 ? deltaY * 16 : deltaMode === 2 ? deltaY * scroller.clientHeight : deltaY;
        scroller.scrollTop += dy;
      }
    }
    return;
  }
  if (e.data && e.data._nfCardTouch) {
    const iframe = /** @type {HTMLIFrameElement|null} */ (document.querySelector(`iframe[data-nf-card-id="${e.data.id}"]`));
    if (iframe) {
      const scroller = findScrollableParent(iframe);
      if (scroller) {
        const typedFrame = /** @type {{_nfTouchLastTop?: number}} */ (/** @type {unknown} */ (iframe));
        if (e.data._nfCardTouch.phase === 'start') {
          cancelSettleBottom(scroller);
          typedFrame._nfTouchLastTop = scroller.scrollTop;
        } else if (e.data._nfCardTouch.phase === 'move') {
          if (scroller.scrollTop === typedFrame._nfTouchLastTop) {
            scroller.scrollTop += e.data._nfCardTouch.deltaY;
          }
          typedFrame._nfTouchLastTop = scroller.scrollTop;
        }
      }
    }
    return;
  }
  // Phone-width card fit (card-mobile-fit batch, 2026-12-12): the frame reports
  // whether its content is wider than the card can show — either the whole card
  // is now a horizontal scroller or an element-level `.nf-card-hscroll` holds
  // content wider than the card. Only then does the shell show the swipe hint
  // (`.html-card-wrap.is-wide`, chat.css); a card that fits natively never gets
  // the class, so the ordinary case is visually unchanged.
  if (e.data && typeof e.data._nfCardWide === 'boolean') {
    const wideIframe = /** @type {HTMLIFrameElement|null} */ (document.querySelector(`iframe[data-nf-card-id="${e.data.id}"]`));
    const wideWrap = wideIframe && wideIframe.closest('.html-card-wrap');
    // 零侵入按「设备语义」判定（B 段 ① + 退回 2, 2026-12-12）：the swipe hint and
    // the right-edge fade are PHONE affordances — the desktop shell has the width
    // to show the card and must render exactly as it did before the batch (a 26px
    // hint strip plus a 24px fade on cards that merely hold a `.nf-card-hscroll`
    // is intrusion, not information). But the gate cannot be `body.mobile-layer`
    // alone: a phone in LANDSCAPE (844×390) hands the shell back to the desktop
    // layout while the card is still a whole-card horizontal scroller, so the hint
    // must stay there. Device semantics — mobile page layer OR a touch-primary
    // pointer — covers both; a mouse-driven 1280 shell matches neither and stays
    // byte-identical. The frame keeps measuring and reporting unchanged; the shell
    // decides where the class may appear, and CSS applies the identical gate
    // (chat.css, same media query) so a stray class can never leak a strip.
    if (wideWrap) wideWrap.classList.toggle('is-wide',
      e.data._nfCardWide && (isMobileLayer() || window.matchMedia('(pointer: coarse)').matches));
    return;
  }
  // Runaway-fuse trip notice (see buildHeightScript): the frame froze its own
  // height. Mark the iframe so the wrap's width observer knows to re-arm it
  // when the card re-flows.
  if (e.data && e.data._nfCardFused) {
    const fused = document.querySelector(`iframe[data-nf-card-id="${e.data.id}"]`);
    if (fused) (/** @type {{_nfFused?: boolean}} */ (fused))._nfFused = true;
    return;
  }
  if (!e.data || !e.data._nfCardH) return;
  const iframe = /** @type {HTMLIFrameElement|null} */ (document.querySelector(`iframe[data-nf-card-id="${e.data.id}"]`));
  if (iframe) {
    const isFirst = !_firstHeightDone.has(e.data.id);
    if (isFirst) {
      _firstHeightDone.add(e.data.id);
    }
    const oldHeight = iframe.style.height;
    const newHeight = e.data._nfCardH + 'px';
    // Height collapse protection: if the iframe already has a reasonable
    // height, ignore suspiciously small reports that would clip all content.
    // These can occur from transient layout changes during font/image loading
    // or browser resource management discarding and partially restoring the
    // iframe's browsing context.
    const oldHeightNum = parseInt(oldHeight) || 0;
    if (oldHeightNum > 50 && e.data._nfCardH < 20) return;
    // Track whether height actually changed (first measurement always counts as "changed")
    const heightChanged = !oldHeight || oldHeight !== newHeight;
    iframe.style.height = newHeight;
    // On first measurement: reveal
    if (isFirst) {
      iframe.style.opacity = '1';
    }
    // If height changed, ensure scroll position still shows the card bottom.
    // Works for first measurement (oldHeight == '' → heightChanged = true) and subsequent resizes.
    if (heightChanged) {
      const view = state.getActiveView ? state.getActiveView() : null;
      const chat = view && view.dom.chat;
      if (!chat) return;
      // Ownership rule (msgsearch v2, 2026-09-11): only a card that actually
      // lives inside the active view's chat may drive that chat's scroll
      // restoration. Cards drawn outside it — a detached message window
      // (search float, retired 2026-10-31) or the search-result list inside the search modal —
      // own a different scroll container and must never move the session the
      // user is reading.
      if (!chat.contains(iframe)) return;
      // A-branch: shared NEAR_BOTTOM_PX unit (was a local 100) — a card that
      // grows while the user is reading history must not move their viewport.
      const nearBottom = isNearBottom(chat);
      if (nearBottom) {
        requestAnimationFrame(() => {
          chat.scrollTop = chat.scrollHeight;
          const v = state.getActiveView ? state.getActiveView() : null;
          if (v) v.stream.scrollSnapped = true;
        });
      } else {
        smartScroll();
      }
    }
  }
});

// ===== Card interaction: accumulate + submit =====
const _cardAccumulator = {};
// Last-activity timestamp per origin — drives the TTL prune below (D5,
// mem-diag 20260907: entries were previously only cleared on submit, so
// abandoned interactions accumulated forever).
const CARD_ACCUM_TTL_MS = 10 * 60 * 1000;
const _cardAccumTs = new Map();

function pruneCardAccumulator(now = Date.now()) {
  for (const [origin, ts] of _cardAccumTs) {
    if (now - ts > CARD_ACCUM_TTL_MS) {
      _cardAccumTs.delete(origin);
      delete _cardAccumulator[origin];
    }
  }
}

/** Drop all in-progress card interaction accumulations. Card iframes are
 *  destroyed on session switch/delete, so their pending selections are
 *  unreachable orphans past that point (D5, mem-diag 20260907). */
export function resetCardAccumulator() {
  for (const k of Object.keys(_cardAccumulator)) delete _cardAccumulator[k];
  _cardAccumTs.clear();
}

/**
 * Listen for card interaction messages.
 * Protocol:
 *   { _nfCardAction: 'accumulate', data: {...} }  — store data, no LLM trigger
 *   { _nfCardAction: 'submit', data: {...} }      — send accumulated data to LLM
 * Cards can send accumulate on each user action (select, click, etc.),
 * then submit when the user clicks a confirm button.
 */
window.addEventListener('message', (e) => {
  if (!e.data || !e.data._nfCardAction) return;
  const action = e.data._nfCardAction;
  const data = e.data.data || {};

  if (action === 'accumulate') {
    pruneCardAccumulator();
    // Merge into accumulator (per card iframe origin)
    const key = e.origin;
    if (!_cardAccumulator[key]) _cardAccumulator[key] = {};
    Object.assign(_cardAccumulator[key], data);
    _cardAccumTs.set(key, Date.now());
  } else if (action === 'submit') {
    // Merge any accumulated data with the submit payload
    const key = e.origin;
    _cardAccumTs.delete(key);
    const accumulated = _cardAccumulator[key] || {};
    const merged = { ...accumulated, ...data };
    delete _cardAccumulator[key];

    // Send to LLM as injected user message
    const text = `[Card Interaction] ${JSON.stringify(merged)}`;
    import('./input.js').then(({ injectUserMessage }) => {
      injectUserMessage(text, { silent: false });
    });
  }
});
// The `/api/nf-file` matcher, the candidate scanner and the ticket injector
// all live in nfTicket.js (`nfFileUrlRe` / `nfFilePathsIn` / `injectTickets`)
// so the card path and the Canvas viewer path cannot drift apart — the
// self-correction ⑨ boundary bug (`)`-exclusion) existed precisely because
// two copies of the same regex could disagree.

/** Build the load-failure placeholder script injected into srcdoc.
 *
 *  2026-09-11 (carderr batch): a card whose <img>/<video>/<audio> failed to
 *  load (unresolved local reference, file deleted after the tool call, 403,
 *  missing token) used to render as an invisible empty box — indistinguishable
 *  from an intentional blank. The author hit this with
 *  `<img src="~/projects/gamma-telescope/reports/…svg">` (path did not exist
 *  after `~` expansion) and saw an empty graph.
 *
 *  The injected script replaces the failed element with a visible placeholder
 *  carrying the alt text, a failure hint and the original src. Notes:
 *   - resource `error` events do not bubble, so the listener is registered in
 *     the capture phase on window, from <head> (before any media is parsed);
 *   - the credential is stripped from the displayed src — a placeholder must
 *     never print a token or ticket query parameter. The stripper is NOT
 *     reimplemented here: the one implementation lives in nfTicket.js
 *     (`stripCredentialParams`) and is inlined by source into this injected
 *     script, because a srcdoc script cannot import a module. Same function
 *     the markdown image tooltip uses — one regex, no drift (C2-19);
 *   - <video>/<audio> carry preload="none" (see renderHtmlCard), so their
 *     placeholder appears when the user presses play, not on card load;
 *   - scope is img/video/audio (+ a <source> child targets its media parent);
 *     <script>/<link>/CSS url() failures are NOT covered (registered as an
 *     open gap in the batch report, deliberately not widened here). */
function buildMediaFallbackScript(id) {
  const labels = JSON.stringify({ failed: t('card.imageFailed'), ticket: t('card.imageTicketFailed'), fetch: t('card.imageFetchFailed'), empty: t('card.imageEmpty'), retry: t('card.imageRetry') }).replace(/</g, '\\u003c');
  return `<script>
(function(){
  var labels=${labels}, cardId=${id};
  var HINT='This reference was not proxied or the file is unreachable. The Card tool result lists unresolved references (warnings).';
  var stripToken=${stripCredentialParams.toString()};
  function placeholder(el,src){
    var tag=(el.tagName||'media').toLowerCase();
    var alt=(el.getAttribute&&el.getAttribute('alt'))||'';
    var box=document.createElement('div');
    box.setAttribute('data-nf-load-error','1');
    box.style.cssText='box-sizing:border-box;width:100%;max-width:100%;padding:var(--ds-space-block-y) var(--ds-space-3);margin:0;border:1px dashed var(--color-border,rgba(127,127,127,0.55));border-radius:var(--ds-radius-input);background:var(--color-surface,transparent);color:var(--color-text-muted,#8b8e96);font-size:var(--ds-fs-hint);line-height:1.5;word-break:break-all;font-family:-apple-system,BlinkMacSystemFont,"SF Pro Text","Helvetica Neue",sans-serif';
    var head=document.createElement('div');
    head.style.cssText='color:var(--color-text,#1b1e26);font-weight:500';
    var isImage=tag==='img';
    var clean=stripToken(src);
    var filename='';
    try { var u=new URL(clean,document.baseURI); filename=(u.searchParams.get('path')||u.pathname).split('/').pop()||''; filename=decodeURIComponent(filename); } catch(e) {}
    head.textContent=isImage?labels.failed+(filename?' · '+filename:''):tag+' could not be loaded'+(alt?' — '+alt:'');
    var why=document.createElement('div');
    why.textContent=isImage?(el.getAttribute('data-nf-empty')?labels.empty:(src.indexOf('/api/nf-file?path=')>=0&&!/[?&]ticket=/.test(src)?labels.ticket:labels.fetch)):HINT;
    var code=document.createElement('code');
    code.textContent='src: '+stripToken(src);
    box.appendChild(head);
    box.appendChild(why);
    box.appendChild(code);
    if(isImage){
      var retry=document.createElement('button'); retry.type='button'; retry.textContent=labels.retry;
      retry.addEventListener('click',function(){retry.disabled=true;parent.postMessage({_nfCardRetry:cardId},'*');});
      box.appendChild(retry);
    }
    if(el.parentNode) el.parentNode.replaceChild(box,el);
  }
  window.addEventListener('error',function(ev){
    var t=ev.target;
    if(!t||!t.tagName) return;
    var reported=(t.getAttribute&&t.getAttribute('src'))||t.currentSrc||'';
    var tag=t.tagName.toUpperCase();
    if(tag==='SOURCE'){
      var host=t.parentNode;
      if(!host||!host.tagName) return;
      var hostTag=host.tagName.toUpperCase();
      if(hostTag!=='VIDEO'&&hostTag!=='AUDIO') return;
      t=host;
      tag=hostTag;
    }
    if(tag!=='IMG'&&tag!=='VIDEO'&&tag!=='AUDIO') return;
    if(t.getAttribute('data-nf-load-error')) return;
    if(!reported) reported=t.currentSrc||'';
    t.setAttribute('data-nf-load-error','1');
    placeholder(t,reported);
  },true);
  document.addEventListener('load',function(ev){
    var img=ev.target;
    if(img&&img.tagName==='IMG'&&img.complete&&img.naturalWidth===0&&!img.getAttribute('data-nf-load-error')){
      img.setAttribute('data-nf-empty','1'); img.setAttribute('data-nf-load-error','1'); placeholder(img,img.currentSrc||img.getAttribute('src')||'');
    }
  },true);
})();
</script>`;
}

/** Render the unresolved-reference notice above a card.
 *
 *  2026-09-11 (carderr batch): the Card tool now reports every local reference
 *  it could not proxy in its payload (`warnings`). Replaying a persisted
 *  session keeps them, so the notice is rebuilt from the payload instead of
 *  being a one-shot render artifact. Values come from the agent's HTML —
 *  textContent only, never innerHTML.
 *
 *  2026-09-11 (toolfail batch): exported, because the Canvas HTML viewer
 *  renders the exact same notice from the `popFile` item's `warnings` (the Pop
 *  tool reads a local HTML file and its images may fail the same way). One
 *  renderer, one CSS class — used as `renderCardWarnings(host, iframe, list)`. */
export function renderCardWarnings(wrap, iframe, warnings) {
  if (!warnings || !warnings.length) return null;
  const box = document.createElement('div');
  box.className = 'html-card-warning';
  const head = document.createElement('div');
  head.className = 'html-card-warning-head';
  head.textContent = warnings.length === 1
    ? '1 file reference could not be proxied'
    : warnings.length + ' file references could not be proxied';
  box.appendChild(head);
  const list = document.createElement('ul');
  list.className = 'html-card-warning-list';
  warnings.forEach((w) => {
    const item = document.createElement('li');
    const ref = document.createElement('code');
    const ww = w || {};
    const count = Number(ww.count) > 1 ? ' (x' + ww.count + ')' : '';
    ref.textContent = String(ww.ref || '(unknown reference)') + count;
    item.appendChild(ref);
    const why = document.createElement('span');
    why.textContent = ' — ' + String(ww.reason || 'unknown') + (ww.detail ? ': ' + String(ww.detail) : '');
    item.appendChild(why);
    list.appendChild(item);
  });
  box.appendChild(list);
  wrap.insertBefore(box, iframe);
  return box;
}

/** Render HTML content inside a sandboxed iframe.
 *  Uses lazy loading: the iframe's srcdoc is not set until it scrolls near the
 *  viewport (IntersectionObserver). This prevents dozens of iframe browsing
 *  contexts — each with its own DOM, JS engine, and network requests — from
 *  being created simultaneously when a session with many cards is opened.
 *  Additionally, <audio>/<video> elements get preload="none" so the browser
 *  never auto-fetches media files; the user must click play. */
function renderHtmlCard(container, html, title, warnings) {
  container.innerHTML = '';
  // One global listener for the whole app (idempotent) — the chat card is a
  // second producer of the same _nfOpenLocalFile / _nfOpenExternalUrl messages.
  bindLocalLinkBridge();

  const wrap = document.createElement('div');
  wrap.className = 'html-card-wrap';

  const id = ++_iframeId;
  const themeCSS = buildThemeVarsCSS();
  const heightScript = buildHeightScript(id);
  const fitScript = buildFitScript(id);
  const mediaFallbackScript = buildMediaFallbackScript(id);

  // Add preload="none" to <audio>/<video> elements that don't already have it.
  // Without this, a session with 200+ audio elements causes the browser to
  // simultaneously fetch and decode all files on load, freezing the page.
  let processedHtml = String(html || '');
  processedHtml = processedHtml.replace(/(<audio\b(?![^>]*\bpreload=)[^>]*)(\s*\/?>)/gi, '$1 preload="none"$2');
  processedHtml = processedHtml.replace(/(<video\b(?![^>]*\bpreload=)[^>]*)(\s*\/?>)/gi, '$1 preload="none"$2');

  // #nf-wrap: width:100% fills the available card width.
  // SVGs with width:100% scale proportionally via viewBox + height:auto.
  // No fit-content deadlock — the width chain is: chat panel → row → container → wrap → iframe → nf-wrap, all 100%.
  //
  // 2026-09-11 (C batch, C2-15): the srcdoc is a FUNCTION of the tickets, not a
  // template constant. The old `const srcdoc` baked the credential in at
  // construction time and then re-used that same string for the lazy first
  // mount, the blank-recovery re-mount and the 3s safety mount — so a ticket
  // either expired before the card was ever shown (lazy iframes) or was
  // replayed across mounts (T2, both forbidden). The credential now enters at
  // exactly one point: `injectFileTickets(processedHtml, tickets)` below.
  // 2026-12-12 (card-mobile-fit batch, author ruling ②): the phone fallback.
  // `:where()` keeps the selector at ZERO specificity — a broad `min-width:0`
  // is what removes the min-content floor that widened whole cards, but it must
  // not outrank `.nf-card-hscroll>table{min-width:100%}` (a table squeezed below
  // its content would be worse than the clipping this fixes).
  const srcdocHead = `<!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><style>${themeCSS}html,body{margin:0;padding:0;font-size:var(--ds-fs-title);line-height:1.5;box-sizing:border-box;word-wrap:break-word;overflow-wrap:break-word;background:var(--color-bg);color:var(--color-text);width:100%;max-width:100%!important;height:auto!important;min-height:0!important;max-height:none!important;overflow-x:hidden!important;overflow-y:hidden!important;touch-action:pan-y;}*,*:before,*:after{box-sizing:inherit;}svg{max-width:100%;height:auto;}svg text{font-size:min(max(14px,100%),5vw);}img{max-width:100%;height:auto;}.nf-card-hscroll{display:block;width:100%;max-width:100%!important;min-width:0;overflow-x:auto!important;overflow-y:hidden!important;-webkit-overflow-scrolling:touch;overscroll-behavior-x:contain;touch-action:pan-x pan-y;}.nf-card-hscroll>table,.nf-card-hscroll>pre{min-width:100%;margin:0;}#nf-wrap{min-width:0;max-width:100%}.nf-narrow :where(*){min-width:0}</style>${mediaFallbackScript}</head><body><div id="nf-wrap" style="width:100%;max-width:100%;box-sizing:border-box;overflow-x:hidden;height:auto;min-height:0;">`;
  // localLinkNavScript(): the card's half of the local-link channel (parent
  // half = bindLocalLinkBridge below). Inside #nf-wrap's sibling position so
  // the height script's measurement of the wrapper is unaffected.
  //
  // imgClickScript() (card-image-zoom batch, 2026-09-28, author order): the
  // card's half of the image-preview channel. The Canvas HTML viewer has
  // forwarded `_nfImagePreview` since the 2026-09-11 C batch while the card
  // injected no producer, so an image embedded in a Card was a dead click.
  // The author's order asked for an image embedded in a Card tool to open on
  // click exactly as an image embedded in Canvas does. Same script function as
  // the Canvas leg — one producer, one payload shape. It sits in the same tail
  // as the link script so the height script's measurement of #nf-wrap (which
  // closes above) is untouched, and it changes no existing message:
  // `_nfCardH` / `_nfCardFused` / `_nfThemeVars` / `_nfOpenLocalFile` keep
  // their shape.
  const srcdocTail = `</div><style id="nf-card-lock">html,body{height:auto!important;min-height:0!important;max-height:none!important;overflow-x:hidden!important;overflow-y:hidden!important;max-width:100%!important;touch-action:pan-y;}</style>${localLinkNavScript()}${imgClickScript()}${heightScript}${fitScript}</body></html>`;
  /** @param {Map<string, string>} [tickets] */
  const buildSrcdoc = (tickets) =>
    srcdocHead + injectTickets(processedHtml, tickets || new Map()) + srcdocTail;

  // Mint candidates, computed once: the paths this card actually references.
  // Empty ⇒ every mint call short-circuits with zero requests (§4.3 F1).
  const filePaths = nfFilePathsIn(processedHtml);
  /** @param {boolean} fresh true ⇒ re-mint (never reuse the previous value) */
  const mintForCard = (fresh) => {
    if (filePaths.length === 0) return Promise.resolve(new Map());
    return fresh ? reMintAll(filePaths) : mintTickets(filePaths);
  };

  const iframe = document.createElement('iframe');
  iframe.className = 'html-card-iframe';
  iframe.setAttribute('sandbox', 'allow-scripts allow-same-origin');
  iframe.setAttribute('scrolling', 'no');
  // dataset is a DOMStringMap: assignment stringifies the numeric id.
  iframe.dataset.nfCardId = String(id);
  wrap.appendChild(iframe);

  // Unresolved local references reported by the Card tool (carderr batch):
  // list them above the card so a broken asset is never a silent blank box.
  renderCardWarnings(wrap, iframe, warnings);

  // Phone-width swipe hint (card-mobile-fit batch): inert until the frame's fit
  // script reports wide content (`_nfCardWide` above toggles `.is-wide`). The
  // node always exists so the class toggle stays a pure CSS switch — no DOM
  // churn inside the message handler. No new "open in Canvas" entry: the card
  // shell has none today and this batch does not add one.
  const wideHint = document.createElement('div');
  wideHint.className = 'html-card-wide-hint';
  wideHint.textContent = t('card.wideHint');
  wrap.appendChild(wideHint);

  container.appendChild(wrap);

  // Re-arm a fused (viewport-dependent content, see buildHeightScript) card
  // when its width changes: only the parent knows about re-flows — any
  // anchor inside the frame would itself move with the fuse clamp. Normal
  // (non-fused) cards don't need this: their in-frame ResizeObserver picks
  // up width-driven height changes on its own.
  let lastWrapW = 0;
  const widthObserver = new ResizeObserver(() => {
    const w = Math.round(wrap.getBoundingClientRect().width);
    if (Math.abs(w - lastWrapW) <= 2) return;
    lastWrapW = w;
    if (/** @type {{_nfFused?: boolean}} */ (iframe)._nfFused) {
      try { iframe.contentWindow.postMessage({ _nfCardRemeasure: true, id }, '*'); } catch (err) { /* dead frame */ }
    }
  });
  widthObserver.observe(wrap);

  // Lazy loading: defer srcdoc until the iframe is near the viewport.
  // This prevents all card iframes in a session from being created and
  // parsed at once — only visible (+ margin) cards are instantiated.
  let srcdocSet = false;
  let lastReloadCheck = 0;
  // Set by _nfCleanup: a mint that resolves after the card was released must
  // not write srcdoc back onto a dead iframe.
  let disposed = false;
  const retryCard = (event) => {
    if (event.source !== iframe.contentWindow || !event.data || event.data._nfCardRetry !== id) return;
    mintForCard(true).then((tickets) => {
      if (!disposed) iframe.setAttribute('srcdoc', buildSrcdoc(tickets));
    });
  };
  window.addEventListener('message', retryCard);

  const applySrcdoc = () => {
    if (srcdocSet) return;
    srcdocSet = true;
    // Set the reload throttle baseline so we don't attempt a reload check
    // during the initial load (the iframe's size change from 0→150px can
    // re-trigger the IntersectionObserver while content is still parsing).
    lastReloadCheck = Date.now();
    // T1: mint at the moment of mounting, i.e. after the lazy observer fired —
    // never at construction. §4.3 F5: the mint resolves (never rejects), so a
    // mint outage yields a ticket-free srcdoc and the existing per-element
    // failure chain, not a blank card and never an unhandled rejection.
    mintForCard(false)
      .then((tickets) => {
        if (!disposed) iframe.setAttribute('srcdoc', buildSrcdoc(tickets));
      })
      .catch(() => {
        if (!disposed) iframe.setAttribute('srcdoc', buildSrcdoc());
      });
    // Fallback: force iframe visible after 800ms even if the height postMessage
    // hasn't arrived yet. During active streaming the browser event loop may be
    // busy processing WebSocket messages, delaying postMessage handling and
    // leaving the card stuck at opacity:0 (blank bubble).
    setTimeout(() => {
      if (iframe.style.opacity !== '1') {
        iframe.style.opacity = '1';
        iframe.style.minHeight = '20px';
      }
    }, 800);
  };

  // Check if the iframe's content has been lost (browser may discard iframe
  // browsing contexts under memory pressure when they scroll far out of view)
  // and reload from srcdoc if needed. Called when the iframe re-enters the
  // viewport via IntersectionObserver.
  const reloadIfBlank = () => {
    if (!srcdocSet) return;
    // Throttle: at most one check per 2s per card
    const now = Date.now();
    if (now - lastReloadCheck < 2000) return;
    lastReloadCheck = now;

    let needsReload = false;
    try {
      const doc = iframe.contentDocument;
      if (!doc || !doc.body) {
        // Browsing context was destroyed by the browser
        needsReload = true;
      } else {
        const innerWrap = doc.body.querySelector('#nf-wrap');
        if (!innerWrap || (innerWrap.children.length === 0 && !innerWrap.textContent.trim())) {
          // Content rendered but is now empty
          needsReload = true;
        }
      }
    } catch (e) {
      // Cross-origin — can't inspect, skip
      return;
    }

    if (needsReload) {
      // Force reload by re-applying srcdoc. Removing and re-adding the
      // attribute in the same frame doesn't always trigger a navigation,
      // so we use requestAnimationFrame to ensure the browser processes
      // the removal before re-adding.
      //
      // T2 ②: a re-mount must MINT AGAIN, never replay the previous srcdoc.
      // The browser may discard a far-out-of-view iframe arbitrarily later
      // (minutes), so the ticket from the first mount is likely expired by the
      // time the user scrolls back — and replaying it would also keep one
      // credential alive across two mounts.
      iframe.removeAttribute('srcdoc');
      mintForCard(true)
        .then((tickets) => {
          if (disposed) return;
          requestAnimationFrame(() => {
            if (!disposed) iframe.setAttribute('srcdoc', buildSrcdoc(tickets));
          });
        })
        .catch(() => { /* mint never rejects; nothing to recover here */ });
    }
  };

  if ('IntersectionObserver' in window) {
    const io = new IntersectionObserver((entries) => {
      if (entries.some(e => e.isIntersecting)) {
        if (!srcdocSet) {
          applySrcdoc();
        } else {
          reloadIfBlank();
        }
        // Don't disconnect — keep observing so we can detect and reload
        // blank cards (e.g. browser-discarded iframes) when they scroll
        // back into view.
      }
    }, { rootMargin: '300px' });
    io.observe(iframe);
    // Register cleanup so mass DOM removal (session switch, history
    // reload) can release the observer + iframe browsing context instead
    // of leaking them (each leaked iframe keeps its own DOM+JS engine).
    (/** @type {{_nfCleanup?: () => void}} */ (iframe))._nfCleanup = () => {
      disposed = true;
      window.removeEventListener('message', retryCard);
      io.disconnect();
      widthObserver.disconnect();
      _firstHeightDone.delete(id);
      // Drop the credential with the frame: the srcdoc attribute holds live
      // `&ticket=` values, and a detached iframe can outlive the card node in
      // a memory snapshot (T2 ③ — no credential in a serializable surface).
      iframe.removeAttribute('srcdoc');
    };
    // Safety timeout: load after 3s even if observer never fires
    // (e.g. display:none ancestor, or already in viewport before observer attaches).
    setTimeout(applySrcdoc, 3000);
  } else {
    (/** @type {{_nfCleanup?: () => void}} */ (iframe))._nfCleanup = () => {
      disposed = true;
      window.removeEventListener('message', retryCard);
      widthObserver.disconnect();
      _firstHeightDone.delete(id);
      iframe.removeAttribute('srcdoc');
    };
    applySrcdoc();
  }
}

/** Release all card iframes under root: disconnect their IntersectionObservers,
 *  clear first-height tracking, and drop srcdoc so the browsing contexts can
 *  be GC'd. MUST be called before mass-removing chat DOM (innerHTML = '') —
 *  otherwise observers keep the iframes (and their independent browsing
 *  contexts, 2-10MB each) alive forever. */
export function cleanupCardIframes(root) {
  if (!root || !root.querySelectorAll) return;
  root.querySelectorAll('iframe[data-nf-card-id]').forEach(f => {
    try { if (f._nfCleanup) f._nfCleanup(); } catch (e) { /* non-critical */ }
  });
}

/**
 * Try to render a tool card using the universal HTML renderer.
 * Accepts:
 *  - A string with ___<AGENT>_HTML___ or ___<AGENT>_JSON___ markers (legacy)
 *  - An object {html, title} for direct rendering (preferred)
 *  - An object with .content string containing markers (from persistence)
 */
export function renderWithRegistry(container, text, toolName) {
  // Direct {html, title} object — used by Card tool (no marker needed)
  if (text && typeof text === 'object' && !Array.isArray(text) && text.html) {
    renderHtmlCard(container, text.html, text.title || '', text.warnings);
    return true;
  }

  // Extract string from wrapped object (persistence format: {content, summary, ...})
  if (text && typeof text === 'object' && !Array.isArray(text)) {
    text = text.content || text.summary || '';
  }
  if (typeof text !== 'string') text = '';

  const receipt = parseHandoffReceiptPayload(text);
  if (receipt) {
    return renderHandoffReceiptCard(container, receipt);
  }
  const normalizedTool = typeof toolName === 'string' ? toolName.split('(')[0].split('\n')[0].trim() : '';
  if (normalizedTool === 'HandoffToBot' || normalizedTool === 'SendMessage') {
    const sel = parseBotSelectionPayload(text);
    if (sel) {
      return renderBotSelectionCard(container, sel);
    }
  }

  const htmlMatch = text && text.match(/^___\w+_HTML___/);
  if (htmlMatch) {
    try {
      const json = text.substring(htmlMatch[0].length);
      const data = JSON.parse(json);
      if (data.html) {
        renderHtmlCard(container, data.html, data.title || '', data.warnings);
        return true;
      }
    } catch (e) {}
  }

  // Legacy ___<AGENT>_JSON___ marker (backward compat)
  const jsonMatch = text && text.match(/^___\w+_JSON___/);
  if (jsonMatch) {
    try {
      const json = text.substring(jsonMatch[0].length);
      const data = JSON.parse(json);
      const inner = data.data || data;
      if (inner.html) {
        renderHtmlCard(container, inner.html, inner.title || '', inner.warnings);
        return true;
      }
    } catch (e) {}
  }

  return false;
}

/**
 * Watch for system theme changes (light/dark) and propagate the new CSS
 * custom properties to all rendered card iframes so they update live.
 */
(function initThemeWatcher() {
  const mq = window.matchMedia('(prefers-color-scheme: dark)');
  const handler = () => {
    const css = buildThemeVarsCSS();
    if (!css) return;
    const vars = extractThemeVars(css);
    document.querySelectorAll('iframe[data-nf-card-id]').forEach(iframe => {
      const frame = /** @type {HTMLIFrameElement} */ (iframe);
      try {
        if (frame.contentWindow) {
          frame.contentWindow.postMessage({ _nfThemeVars: vars }, '*');
        }
      } catch (e) { /* cross-origin iframe, skip */ }
    });
  };
  mq.addEventListener('change', handler);
})();
