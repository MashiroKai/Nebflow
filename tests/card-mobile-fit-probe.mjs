// card-mobile-fit-probe.mjs — the ONE measurement for phone-width card overflow.
//
// Shared by the gate (`tests/card-mobile-fit.spec.mjs` M1–M7) and by the full
// historical-corpus sweep that produced the delivery numbers, so the acceptance
// count and the regression gate cannot drift apart.
//
// Read this before changing a threshold:
//   · The clipping boundary is `#nf-wrap`'s own client box, NOT the frame
//     viewport. The wrap is `overflow-x:hidden` and `width:100%` of body, and
//     card CSS routinely pads body (`body{padding:22px}` — exactly the 22px the
//     diagnosis saw), so the width a card actually gets is the wrap's client
//     width and everything past it is clipped by the wrap regardless of how much
//     frame width is left over.
//   · Elements under a clipping/scrolling ancestor are SKIPPED: their overflow
//     belongs to a scroller the user can drag, so it is reachable, not lost.
//   · An element that clips or scrolls its own content is bounded by its BOX.
//     Its `scrollWidth` is not lost width — a `white-space:nowrap;overflow:hidden`
//     line has scrollWidth ≫ clientWidth by design, and so does every
//     `.nf-card-hscroll`. Counting those is what produced the diagnosis probe's
//     phantom 474px on a card whose content was fully reachable.
//   · When `#nf-wrap` itself is the horizontal scroller the whole card is
//     reachable at once ⇒ `unreach` is 0 by definition; `raw` still reports the
//     geometric excess so a stuck scroll branch cannot hide behind the rule.
//
// Returns (all numbers in CSS px):
//   vw / clientW      wrap client width (the clipping boundary)
//   raw               measured excess over that boundary, before the scroll rule
//   unreach           reachable-adjusted excess — the acceptance number (must be ≤1)
//   worst             tag of the worst offender (diagnostics only)
//   zoom              effective zoom on #nf-wrap (1 = none)
//   zoomInline        the inline zoom the shell wrote ('' = none)
//   wrapOx            computed overflow-x of #nf-wrap
//   wrapScroll        true ⇒ #nf-wrap is an active horizontal scroller
//   wrapScrollW/cliW  its scroll/client widths (scroll branch audit)
//   innerScrollers    count of `.nf-card-hscroll` boxes with wider content
//   bodyScrollH       content height the frame must report
//   narrow            true ⇒ the min-content relief (min-width:0 descendants) is on
//   mode              'native' | 'zoom' | 'scroll'
//
// RUN INSIDE THE CARD FRAME (Playwright: `frame.evaluate(probeCardFrame)`); it
// measures the frame's own document, so the caller must target the card iframe
// and never the host page.
export function probeCardFrame() {
  const doc = document;
  const win = doc.defaultView;
  const w = doc.getElementById('nf-wrap');
  if (!w) return { error: 'no nf-wrap' };
  const cs = win.getComputedStyle(w);
  // The boundary is the wrap's RIGHT EDGE (absolute, visual coordinates) — the
  // wrap is overflow-x:hidden and sits inset from the frame because card CSS
  // pads body, so an edge rather than the frame width is what clips.
  // clientWidth/offsetWidth are reported in the element's OWN zoomed space (with
  // zoom:0.9 a 269px wrap reports 299) while getBoundingClientRect is visual,
  // so the width is scaled by the element's own zoom factor before adding left.
  const wrapRect = w.getBoundingClientRect();
  const wrapZoom = w.offsetWidth > 0 ? wrapRect.width / w.offsetWidth : 1;
  const avail = (w.clientWidth * wrapZoom) || doc.documentElement.clientWidth;
  const edge = w.clientWidth ? wrapRect.left + avail : avail;
  const zoom = parseFloat(cs.zoom) || 1;
  const wrapScroll = (cs.overflowX === 'auto' || cs.overflowX === 'scroll') && w.scrollWidth > w.clientWidth + 1;
  let mx = 0;
  let worst = '';
  const list = doc.body.querySelectorAll('*');
  for (const el of list) {
    if (el === w) continue;
    const tag = el.tagName;
    if (tag === 'SCRIPT' || tag === 'STYLE' || tag === 'LINK' || tag === 'META') continue;
    let clipped = false;
    let p = el.parentElement;
    while (p && p !== doc.body && p !== w) {
      const ox = win.getComputedStyle(p).overflowX;
      if (ox === 'hidden' || ox === 'clip' || ox === 'auto' || ox === 'scroll') { clipped = true; break; }
      p = p.parentElement;
    }
    if (clipped) continue;
    const r = el.getBoundingClientRect();
    if (r.width === 0 && r.height === 0) continue;
    const own = win.getComputedStyle(el).overflowX;
    const selfBounded = own === 'hidden' || own === 'clip' || own === 'auto' || own === 'scroll';
    const ow = el.offsetWidth;
    const z = ow > 0 ? r.width / ow : 1;
    const rt = selfBounded ? r.right : Math.max(r.right, r.left + el.scrollWidth * z);
    if (rt - edge > mx) { mx = rt - edge; worst = tag.toLowerCase(); }
  }
  const inner = [...w.querySelectorAll('.nf-card-hscroll')].filter((x) => x.scrollWidth > x.clientWidth + 1);
  const mode = wrapScroll ? 'scroll' : (zoom < 0.999 ? 'zoom' : 'native');
  return {
    avail: Math.round(avail),
    edge: Math.round(edge),
    vw: Math.round(avail),
    raw: Math.round(mx),
    worst,
    unreach: wrapScroll ? 0 : Math.round(mx),
    zoom: Math.round(zoom * 1000) / 1000,
    zoomInline: w.style.zoom || '',
    wrapOx: cs.overflowX,
    wrapScroll,
    wrapScrollW: w.scrollWidth,
    wrapClientW: w.clientWidth,
    innerScrollers: inner.length,
    narrow: w.classList.contains('nf-narrow'),
    bodyScrollH: doc.body.scrollHeight,
    mode,
  };
}
