# Release RUNBOOK — OSS 制品上传与回读校验闸

- 管辖面：本仓 release 制品（`stand-assembly-<V>.jar`、`latest-beta-version.txt` / `latest-version.txt` 指针）发布到 OSS 的**操作步骤与校验闸**。发布流程（何时发、走哪条线、向谁报备）的权威正文在 stand-dev 插件规范面（`CONTRIBUTING.zh-CN.md` §发布流转），两者冲突以规范面为准；本文只管「字节怎么安全落桶」。
- 依据：2026-12-03 `oss-artifact-verify` 核验批。beta.2 的 OSS 对象经三路下载 + ETag 对账证实完好，但当晚发布批只留了 `PUT 200 / HEAD 200 + content-length + etag` 元数据，RUNBOOK §7 写明的判据「公读 HEAD 200＋sha256/cmp 与本地一致」**没有以实际回读下载的方式执行过**。本 RUNBOOK 把这一步变成不可跳过的闸。
- 教训案例：deps/ 前缀曾因上传到了不存在的桶而静默烂掉 18 天（见 `scripts/upload-deps.sh` 头注）；deps 上传从第一天起就带 GET 回读校验。release 制品自此同权。

## 工具

`scripts/release-oss-verify.py`（stdlib-only Python，与 deps 通道的 ossutil 无关——Windows 发版机不带钉版 ossutil）：

```bash
# 上传 + 强制回读校验（一条命令完成上传与验证，任何一项不符即退出非 0）：
python3 scripts/release-oss-verify.py put stand-assembly-<V>.jar <本地jar> [content-type]

# 对已上传对象补做回读校验（只验证，不上传）：
python3 scripts/release-oss-verify.py verify <key> <本地参照文件>

# 只看元数据：
python3 scripts/release-oss-verify.py head <key>
```

- 桶名从 `brand.conf` 的 `cosBucket` 读取（单一真源）；端点固定 `oss-cn-hangzhou.aliyuncs.com`（RUNBOOK §7 裁定：不用凭据条目里的桶/端点字段）。
- 凭据：环境变量 `OSS_ACCESS_KEY_ID` / `OSS_ACCESS_KEY_SECRET`（与 `upload-deps.sh`、release.yml 同名），或 `--secrets-file`（默认 `~/.stand/secrets/aliyun-oss`）。值只在进程内读取，不打印、不落盘、不进命令行。
- 回读一律走**公读 URL**（消费者实际下载的那条 URL），流式下载 1MiB 分块，比对 sha256 + md5 + 字节长度三关。

## 发布步骤（每个制品都过闸）

1. **jar**：`put stand-assembly-<V>.jar <本地jar>`。
   通过判据（全部满足才算过）：
   - 退出码 `0`；
   - `[ok] PUT etag == local md5`（非分片 PUT 的 ETag 即对象内容 MD5）；
   - `[ok] HEAD size match`；
   - `[ok] GET sha256 match` 且打印的 sha256 与本地 `sha256sum` 一致；
   - `[ok] PUBLISH GATE PASSED`。
   任一 `[FAIL]` 即停：不要改官网清单、不要发 GitHub Release、不要动指针——先排查（换网络路径重跑 `verify`、核对本地文件 sha），修好重新 `put`。
2. **指针**：`put latest-beta-version.txt <本地指针文件> text/plain`（无换行，17 字节样例）。闸同上；另须把回读内容逐字 `cmp` 本地文件。
3. **留痕**：把脚本的完整输出（含 sha256、etag、字节数）贴进发布回执，再进行清单 / GitHub Release / 官网 manifest 等下游动作。
4. 下游（官网 manifest、GitHub Release 附件与说明）不归本文管。

## 红线

- 「上传成功」永远不等于「对象正确」：没有 `PUBLISH GATE PASSED` 行，就视为该制品未发布。
- 不跳过、不mock、不因「HEAD 200 + 大小一致」而省略回读下载——大小一致、内容损坏正是 2026-12-03 设备侧坏包事故的表象。
- 上传前先 `sha256sum` 本地原件并记录；上传后回执里的 sha256 必须能同时追到：本地原件、OSS 回读、（如已挂）GitHub Release 资产三处一致。
- 本机验证或热切 `:6138`（如发版前用本地 assembly 包拉起 `:6138`）须遵守 `CONTRIBUTING.zh-CN.md` §本机热重启防回滚规范：切包前同步落盘到 `PATH` 命中的 CLI 安装目录（Windows 为 `%LOCALAPPDATA%\stand\`）并维护 `current-version` 与旧包备份，切完同时校验 `GET http://127.0.0.1:6138/api/health` 的 `version` 与 `stand version` 一致。
