// Shared create FAB: visual and accessibility contract is centralized here.
const PLUS = '<svg viewBox="0 0 24 24" aria-hidden="true" focusable="false"><path d="M12 5v14M5 12h14"/></svg>';

/** @param {{label:string, onClick:()=>void, className?:string}} options */
export function createFab({ label, onClick, className = '' }) {
  const button = document.createElement('button');
  button.type = 'button';
  button.className = `g2-fab todo-create-fab ${className}`.trim();
  button.setAttribute('aria-label', label);
  button.title = label;
  button.innerHTML = PLUS;
  button.addEventListener('click', onClick);
  return button;
}
