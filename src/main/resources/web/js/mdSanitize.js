// The single Markdown HTML sanitization policy. Build a fresh inert tree; never
// adopt nodes or attributes from the input document.
const HTML = new Set('a abbr b blockquote br button code dd del details div dl dt em h1 h2 h3 h4 h5 h6 hr i img input kbd li mark ol p pre s samp small span strong sub summary sup table tbody td th thead tr u ul var'.split(' '));
const MATH = new Set('math semantics annotation mrow mstyle mi mn mo msup msub msubsup mfrac msqrt mroot mspace mtext mover munder munderover mtable mtr mtd menclose mpadded mphantom'.split(' '));
const SVG = new Set('svg path rect circle line polyline polygon g'.split(' '));
const ATTR = new Set('class id title alt width height type checked disabled start reversed colspan rowspan scope open role tabindex viewbox preserveaspectratio fill stroke stroke-width stroke-linecap stroke-linejoin d x y x1 y1 x2 y2 rx ry cx cy r points transform encoding display xmlns rowspacing columnalign columnspacing scriptlevel displaystyle'.split(' '));
const DROP = new Set('script iframe object embed form meta base style link template textarea select option'.split(' '));
const URLS = new Set(['href','src']);

// Native rich-copy includes DOM attributes; never export page-local math keys.
document.addEventListener('copy', event => {
  const selection = document.getSelection();
  if (!selection || selection.rangeCount === 0 || !event.clipboardData) return;
  const range = selection.getRangeAt(0);
  const common = range.commonAncestorContainer;
  const root = common instanceof Element ? common : common.parentElement;
  const fragment = range.cloneContents();
  if (!root?.closest('[data-ktx]') && !fragment.querySelector('[data-ktx]')) return;
  const holder = document.createElement('div');
  holder.appendChild(fragment);
  holder.querySelectorAll('[data-ktx]').forEach(el => el.removeAttribute('data-ktx'));
  event.clipboardData.setData('text/plain', selection.toString());
  event.clipboardData.setData('text/html', sanitizeMarkdownHtml(holder.innerHTML));
  event.preventDefault();
}, true);
const mathKey = Array.from(crypto.getRandomValues(new Uint8Array(24)), x => x.toString(16).padStart(2, '0')).join('');
const mathStyles = new Set('height width min-width max-width top bottom left right position vertical-align margin margin-left margin-right margin-top margin-bottom padding padding-left padding-right padding-top padding-bottom border-bottom-width border-top-width border-right-width border-left-width color background-color font-size font-weight font-style text-align'.split(' '));
export function markTrustedMath(html) {
  return html.replace(/^<(span)(?=[\s>])/i, `<$1 data-ktx="${mathKey}"`);
}
const HTML_NS = 'http://www.w3.org/1999/xhtml';
const MATH_NS = 'http://www.w3.org/1998/Math/MathML';
const SVG_NS = 'http://www.w3.org/2000/svg';

function safeUrl(value, image) {
  const compact = value.replace(/[\u0000-\u0020\u007f]+/g, '');
  if (image && /^data:image\/(?:png|gif|jpeg|webp|avif|bmp);base64,[a-z0-9+/=]+$/i.test(compact)) return true;
  if (compact.startsWith('//') || compact.startsWith('\\')) return false;
  const match = /^([a-z][a-z0-9+.-]*):/i.exec(compact);
  return !match || /^(https?|mailto)$/i.test(match[1]);
}

export function sanitizeMarkdownHtml(html) {
  const source = new DOMParser().parseFromString(html, 'text/html');
  const inertDoc = document.implementation.createHTMLDocument('');
  const container = inertDoc.createElement('div');
  function copy(node, parent, math = false) {
    if (node.nodeType === Node.TEXT_NODE) { parent.appendChild(inertDoc.createTextNode(node.data)); return; }
    if (node.nodeType !== Node.ELEMENT_NODE) return;
    const tag = node.localName.toLowerCase();
    math = math || node.getAttribute('data-ktx') === mathKey;
    if (DROP.has(tag)) return;
    const ns = node.namespaceURI;
    const allowed = ns === HTML_NS ? HTML.has(tag) || (math && MATH.has(tag)) : ns === MATH_NS ? MATH.has(tag) : ns === SVG_NS && SVG.has(tag);
    if (!allowed) { for (const child of node.childNodes) copy(child, parent, math); return; }
    const out = ns === HTML_NS ? inertDoc.createElement(tag) : inertDoc.createElementNS(ns, node.localName);
    for (const attr of node.attributes) {
      const name = attr.name.toLowerCase();
      if (name.startsWith('on')) continue;
      if (name === 'data-ktx') { if (attr.value === mathKey) out.setAttribute(name, attr.value); continue; }
      if (URLS.has(name)) {
        if ((name === 'href' && tag === 'a' || name === 'src' && tag === 'img') && safeUrl(attr.value, tag === 'img' && name === 'src')) out.setAttribute(name, attr.value);
      } else if (name === 'style') {
        // Preserve common chat/KaTeX styles, but never allow resource loading or legacy script CSS.
        const style = inertDoc.createElement('span').style;
        style.cssText = attr.value;
        let ok = true;
        if (tag === 'span') {
          const permitted = math ? mathStyles : new Set(['color', 'background-color', 'font-weight', 'font-style', 'text-decoration']);
          for (const property of Array.from(style)) {
            const value = style.getPropertyValue(property).toLowerCase();
            if (!permitted.has(property) || value.includes('url(') || value.includes('var(')) style.removeProperty(property);
          }
          if (style.cssText) out.setAttribute('style', math && Array.from(style).length === node.style.length ? attr.value : style.cssText);
        } else {
          for (let i = 0; i < style.length; i++) {
            const value = style.getPropertyValue(style[i]).toLowerCase();
            if (value.includes('url(') || value.includes('expression(') || value.includes('javascript:') || value.includes('image-set(') || value.includes('var(')) ok = false;
          }
          if (ok) out.setAttribute(attr.name, attr.value);
        }
      } else if ((math && (name === 'voffset' || name === 'mathbackground')) || ATTR.has(name) || name.startsWith('aria-') || name.startsWith('data-') || name === 'target' || name === 'rel') {
        out.setAttribute(attr.name, attr.value);
      }
    }
    parent.appendChild(out);
    for (const child of node.childNodes) copy(child, out, math);
  }
  for (const child of source.body.childNodes) copy(child, container);
  return container.innerHTML;
}
