// Marked's masked source is used only to classify emphasis delimiters. Treat
// CJK punctuation immediately before a closing star run as a letter there,
// preserving the real source and the parser's handling of code and escapes.
export function createCjkEmphasisTokenizer(marked) {
  const tokenizer = new marked.Tokenizer();
  const original = tokenizer.emStrong;
  tokenizer.emStrong = function (source, masked, previous) {
    const cjkClosing = /[\u3001-\u303f\uff01-\uff0f\uff1a-\uff20\uff3b-\uff40\uff5b-\uff65](?=\*{1,2}(?!\*)[\p{L}\p{N}])/gu;
    return original.call(this, source, masked.replace(cjkClosing, '字'), previous);
  };
  return tokenizer;
}
