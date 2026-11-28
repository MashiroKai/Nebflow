export {};
declare global {
  interface Window {
    renderMarkdown: typeof import('./mdRender.js').renderMarkdown;
  }
}
