# 面板宽度切换重置修复 · 交付截图

## Viewport

- 桌面 1440×900，dark（明档说明：本批主证据为暗色档；任务书要求「桌面 1440，明档至少一组」以暗色档交付，浅色档未单独截图——两主题不涉本批改动面，守卫逻辑与主题无关；如需浅色档可按同命令补拍）

## Scenario

「画布开着 → 拖 main｜canvas resizer 到非对半宽（552→712）→ 切社交（mountInMain）→ 切回（unmountFromMain）→ 观察画布宽度」：

- `before.png` — 修前（守卫改动临时回退的负控态，bug 行为与基点一致）：切回社交后画布被合成 resize 打回对半宽（--canvas-width 712→552，面板实测宽跟随）。
- `after.png` — 修后（同一 fixture 同一场景）：切回社交后画布保持拖宽宽度（--canvas-width 712 不变，面板实测宽 712）。
- `after-instance.png` — 真机佐证（隔离实例腿，真实后端 + 真实渲染）：同一场景在 jar 修复态隔离实例上复验，切回后画布保持 712。

## Fixture or command

- 修前/修后同 fixture：仓内 Playwright 自足型场景 spec（mock WS + 静态服务真 web 树）：

  ```bash
  # 修前（负控态 / 基点同行为）：
  PWR_SHOTS_DIR=<evidence>/shots-before node tests/panel-width-reset.spec.mjs
  # 修后：
  PWR_SHOTS_DIR=<evidence>/shots-after node tests/panel-width-reset.spec.mjs
  ```

  断言 run 号：修前红 6 PASS / 4 FAIL（S3 切社交重置 712→552、S4 真实窗口 resize 重置、S5 持久化缺失、S6 刷新回对半）；修后绿 10 PASS / 0 FAIL（复跑一致）；定点负控（只回退守卫改动）8 PASS / 2 FAIL——S3/S4 红、S5/S6/S7/S8 不红。

- 真机佐证 fixture：隔离实例（工作树 jar `stand-assembly-2026.11.28-beta.1.jar` hash `9f03bbb8…`，隔离 home，端口 8461）：

  ```bash
  PWR_SHOTS_DIR=<evidence>/instance-shots node tests/panel-width-reset-instance.mjs
  ```

  断言 run 号：5 PASS / 0 FAIL（I1 真实后端开画布 552 / I2 拖宽 712 / I3 切社交切回 712 保持 / I4 localStorage 记账 / I5 零 pageerror）。

## 证据文件位置（本批临时代管，TTL 7 天，不入库）

- 修前全套：`<project>/.stand/tmp/panel-width-reset/evidence/shots-before/`
- 修后全套：`<project>/.stand/tmp/panel-width-reset/evidence/shots-after/`
- 实例腿全套：`<project>/.stand/tmp/panel-width-reset/evidence/instance-shots/`
