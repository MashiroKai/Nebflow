# standref 指针换装封口 · 验证记录（#3475 续席）

分支 `bug/plugins-standref-cutover-seal`：123bb84ff（实现）+ 1b7dc614d（GC 宽限修复）。
基线 111d47a0b（feat/base tip，含 6c899fe93 合入，ancestor 校验通过）。
隔离证据：项目仓 `.stand/tmp/plugins-standref-seal/evidence/iso/`（不入库，见 MANIFEST）。

## 测试门

- CLI 34 测试全过（standref 14 + install 20），含指针翻转/回滚/占用/审计路径。
- Scala 28/28 全过（PluginStandrefSpec 10 项 + 既有），scalafmt 仅触本批两文件
  （曾误扫全仓 950 文件，已 `git restore` 恢复非本批文件）。

## 真实引擎隔离预演 run_iso_seal.py（9 阶段全 PASS，最终轮）

隔离数据根/cwd/dist/回环端口 6201/无插件外网同步；生产包只读拷贝播种，不改生产。

| 阶段 | 内容 | 结果 |
| --- | --- | --- |
| 1 | 生产 1.1.2 真实目录播种（标记/sidecar 缺席核验） | PASS |
| 2 | 分支引擎（assembly ae630d5f…）启动 32.0s，补写协议标记 | PASS |
| B | 基线 1.1.2 注入 len=16137 gate×0 | PASS |
| 3 | 指针迁移→1.3.0，注入 len=18103 gate×3 | PASS |
| 4 | 竞态：6 装换×8 并发会话 | 8/8 kernel-spawned，0 拒绝，386 观察 0 缺席态 |
| 5 | 20 次 SIGKILL 中途装 | 20/20 coherent，版本后验仅 1.1.2/1.3.0 |
| 6 | 真目录被外部进程 cwd 占用时换装 | rc=0，残骸影没，list=1.3.0 |
| 7 | 回滚→1.1.2 注入回归（len=16137 gate×0） | PASS |
| 8 | 降级恢复：删 sidecar+还原备份，生产 jar 看 1.1.2 | PASS |

判拒绝口径：仅以「成功 spawn 的 kernel 节点在 fake-llm 日志新增完整注入块」计数
（回合级 completed 不足以判拒绝）；引擎日志独立核 0 拒绝行。

## 关键 jar / 证据 SHA-256

- 分支 assembly：`target/scala-3.5.2/stand-assembly-2026.11.28-beta.1.jar`
  = `ae630d5fe99dea298410583476b5445edca0009b`
- 证据文件哈希见 tmp MANIFEST（audit 生成，逐文件 sha256）。

## 复现

```sh
sbt assembly                    # 分支构建（hash 须为上值）
python3 <evidence>/iso/run_iso_seal.py   # 9 阶段预演（隔离根，写 /d/stand-tmp 隔离盘）
```
