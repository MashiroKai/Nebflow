#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""p5.js 生成艺术 · 自包含 HTML 构建器（纯标准库）

把 p5 库与用户 sketch 内联进单文件 HTML：产物双击即开。库本体**不随包分发**
（1.0 MB 的第三方 min 文件不该躺在插件包里）——按下面的顺序取，取到就内联：

  1. `--p5 <path>`：显式指定本地库文件；
  2. 缓存命中：`<dataRoot>/tmp/art-p5-<ver>.min.js`（首次构建后留在缓存里，之后离线可用）；
  3. 下载：jsdelivr 上**版本锁定**的 p5（`P5_VERSION`，p5 2.x 与 1.x API 不兼容，禁漂移）；
  4. 都不行：退成 `<script src=CDN>`（产物不再离线自包含，构建器会明确告警）。

用法:
  python3 build_art_html.py --sketch gen_art.js --out <绝对路径.html> --title 标题
"""
import argparse
import os
import sys
import urllib.request
from pathlib import Path

P5_VERSION = "1.11.10"                     # 版本锁定：库版本进文档戳记，禁跟 latest
P5_URL = f"https://cdn.jsdelivr.net/npm/p5@{P5_VERSION}/lib/p5.min.js"
P5_MIN_BYTES = 800_000                     # 小于此值说明拿到的是错误页，不是库

TEMPLATE = """<!doctype html>
<html lang="zh">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>@@TITLE@@</title>
<style>
  :root { --color-bg:#f2f0ea; --color-text:#1b1e26; --color-muted:#8a8f98; }
  @media (prefers-color-scheme: dark) {
    :root { --color-bg:#14161c; --color-text:#e8eaed; --color-muted:#8a8f98; }
  }
  html,body{margin:0;min-height:100%;background:var(--color-bg);color:var(--color-text);
            font-family:system-ui,'Segoe UI','Microsoft YaHei',sans-serif}
  #wrap{display:flex;flex-direction:column;align-items:center;gap:10px;padding:22px 0 30px}
  .badge{font-size:13px;color:var(--color-muted);user-select:none}
  canvas{box-shadow:0 10px 34px rgba(27,30,38,.16);border-radius:2px}
</style>
</head>
<body>
<div id="wrap">
  <div class="badge">@@TITLE@@ · p5.js @@P5NOTE@@</div>
</div>
@@P5@@
<script>
@@SKETCH@@
</script>
</body>
</html>
"""


def data_root() -> Path:
    """与引擎同一口径：STAND_HOME → NEBFLOW_HOME → ~/.stand。"""
    for env in ("STAND_HOME", "NEBFLOW_HOME"):
        if os.environ.get(env):
            return Path(os.environ[env])
    return Path.home() / ".stand"


def load_p5(explicit):
    """返回 (内联的库源码, 说明)。取不到就返回 ("", "CDN 外链降级说明由调用方拼)。"""
    if explicit:
        return Path(explicit).read_text(encoding="utf-8"), f"{P5_VERSION} 内联（指定本地库）"
    cache = data_root() / "tmp" / f"art-p5-{P5_VERSION}.min.js"
    if cache.is_file() and cache.stat().st_size >= P5_MIN_BYTES:
        return cache.read_text(encoding="utf-8"), f"{P5_VERSION} 内联（缓存 {cache}）"
    try:
        with urllib.request.urlopen(P5_URL, timeout=60) as resp:
            blob = resp.read()
        if len(blob) < P5_MIN_BYTES:
            raise OSError(f"{P5_URL} 只回了 {len(blob)} B，不是库本体")
        cache.parent.mkdir(parents=True, exist_ok=True)
        cache.write_bytes(blob)
        return blob.decode("utf-8"), f"{P5_VERSION} 内联（已下载并缓存 {cache}）"
    except Exception as exc:                                  # noqa: BLE001 — 任何取库失败都走外链降级
        print(f"[build_art_html] 取库失败（{exc}）→ 退成 CDN 外链，产物不再离线自包含",
              file=sys.stderr)
        return "", f"{P5_VERSION} CDN 外链（非离线）"


def main() -> None:
    ap = argparse.ArgumentParser(description="p5.js 自包含 HTML 构建器（库不随包分发，按需取）")
    ap.add_argument("--sketch", required=True, help="sketch 源码（gen_art.js）")
    ap.add_argument("--out", required=True, help="输出 HTML 绝对路径")
    ap.add_argument("--title", default="p5.js 生成艺术", help="页面标题/角标")
    ap.add_argument("--p5", default=None, help="本地 p5.min.js 路径（缺省走缓存/下载）")
    a = ap.parse_args()

    lib, note = load_p5(a.p5)
    if lib:
        if "</script" in lib.lower():
            raise SystemExit("p5.min.js 含 </script>，直接内联会截断 HTML——先做转义")
        p5_block, p5_note = f"<script>\n{lib}\n</script>", "自包含内联（离线可用）"
    else:
        p5_block = f'<script src="{P5_URL}"></script>'
        p5_note = "CDN 外链（需联网）"

    html = (TEMPLATE
            .replace("@@TITLE@@", a.title)
            .replace("@@P5NOTE@@", p5_note)
            .replace("@@P5@@", p5_block)
            .replace("@@SKETCH@@", Path(a.sketch).read_text(encoding="utf-8")))
    out = Path(a.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(html, encoding="utf-8")
    print(f"[build_art_html] {out} ({out.stat().st_size/1024:.0f} KB；{note})")


if __name__ == "__main__":
    main()
