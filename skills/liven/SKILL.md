---
name: liven
description: 在 agent 对话里启动本地 Java/Spring Boot 项目并做代码热替换（不重启服务）：用 liven doctor/start/apply/restart/verify 管理 L1（JBR + HotSwapAgent）、L2（自研 Java agent，仅方法体）、L3（重启）。适用于本地开发启动服务、小改动后想立刻生效、或需要判断某类改动能否热替换；不用于远程部署、容器或生产环境。
---

# liven

用 `liven` CLI 把“启动项目 + 修改后热替换”变成可重复流程。所有机器命令向 stdout 输出单行 JSON（`logs`/`help` 除外）；按 `exitCode` 与 `status` 分支，不要靠“进程还活着”假定变更已生效。

## CLI 入口

优先使用本 skill 目录的包装脚本（优先使用同目录 `bin/liven.jar`，不存在时回退到 `~/.liven/bin/liven.jar`）：

- PowerShell：`& "<skill-dir>\bin\liven.cmd" <command> ...`
- Bash：`"<skill-dir>/bin/liven.sh" <command> ...`
- 也可直接 `java -jar <skill-dir>/bin/liven.jar ...`（或 `~/.liven/bin/liven.jar`）

随 skill 分发的 `skills/liven/` 已内置 `bin/liven.jar`，无需本地构建；若两处都找不到 jar，再考虑安装：`npx skills add Lan-zk/liven --skill liven`，或在 liven 仓库执行 `powershell -NoProfile -ExecutionPolicy Bypass -File cli/build.ps1 -Install`（构建需 JDK 21）。不要临时用 Playwright/其他脚本替代。

## 标准流程

1. **探测**：在项目根目录运行 `liven doctor --project <dir>`（可加配置参数，如 `--maven-arg`）。
   - 看 `recommendedLayer`、`supportLevel`、`combo`、`layers.L1/L2/L3` 的 `available/blockers/warnings`。
   - `ok=false`（exit 2）：按 blockers 处理——缺 JBR/HSA 时用 `liven setup --jbr-home <JBR> --hsa-jar <hotswap-agent-2.0.5.jar>` 注册，或改用 L2/L3；未验证组合需显式 `--layer` + `--allow-experimental`。
   - 项目有特殊构建参数/端口时，写入项目根 `.liven.json`（`mavenArgs`、`jbrHome`、`port`、`mainClass`、`module` 等，字段见项目 README；兼容读取旧 `.hotdev.json`）或命令行传入。

2. **启动**：`liven start --project <dir>`。
   - 成功（exit 0）：记住 `layer`、`pid`、`baseUrl`、`port`、`contextPath`、`warnings`、`fallbacks`；若走 auto 回退到 L2/L3，向用户说明原因。
   - L1 会做 canary（touch 主类等 HSA `Reloading` 日志）；L2 会握手自研 agent；L3 仅启动。
   - 失败（exit 3，`status=compile_error/start_failed`）：读 JSON 里的 `buildOutput`/`logTail`/`failures` 修复后重试。

3. **修改后应用**：编辑源码后运行 `liven apply --project <dir>`，按返回 `status` 与退出码处理：

   | status | exit | 处理 |
   |---|---|---|
   | `no_changes` | 0 | 无变化，无需动作 |
   | `compile_error` | 3 | publish 未变；修复编译错误后再次 `apply` |
   | `applied` | 0 | 已热替换（L2 `redefineClasses` 成功，或自动重启完成）；调用 `verify --url ... --expect ...` 验证行为 |
   | `triggered` | 0 | L1 已触发 HSA / L2 类尚未加载；**必须验证行为**（见下） |
   | `restart_required` | 4 | 变更超出当前层能力（`category` 给出原因：`hierarchy_change`、`structural_change`、`annotation_change`、`static_initializer_change`、`delete_or_rename`、`resource_change`、`dirty_session`、`layer_restart_only` 等）。新字节已写入 publish；要生效运行 `liven restart --project <dir>`，随后验证 |
   | `partial` / `rejected` | 4 | 部分或全部类被拒绝；会话标记 dirty；运行 `liven restart`，随后验证 |
   | `session_error` | 5 | agent 不可达/状态异常；先 `liven status`，必要时 `liven restart` 或 `start` |

   - `apply` 默认不自动重启；需要一步完成时可加 `--auto-restart`（或配置 `autoRestartOnUnsupported`）。
   - dirty 会话再次 `apply` 会返回 `restart_required(dirty_session)`；这是保护机制，先 `restart`（或 `--force`/`--auto-restart`）。
   - L1 的 `triggered` **不是成功证明**：HSA 日志只有触发行，没有成功行。不要向用户声称“已生效”，必须用 HTTP/`verify` 验证实际行为。

4. **验证行为**：
   - `liven verify --project <dir> --url http://127.0.0.1:<port><path> --expect <期望文本>`；也可配置 `healthUrl`。
   - `verify` 同时检查进程存活、端口、层健康（L1 启动标记 / L2 agent STATUS）与 HTTP 响应；`status=verified`（exit 0）才算通过。
   - 验证失败时：`liven logs --lines 100`（或 `--err`、`--agent`）看启动/重载错误；必要时 `liven restart` 后再验证。

5. **收尾**：工作结束时或用户要求时 `liven stop --project <dir>`。状态与日志在 `~/.liven/projects/<key>/`（`publish/`、`session.json`、`app.log`、`hotswap-agent.log`），不要手工修改或删除其中的 publish。

## 配置与常见注意点

- **构建 JDK 与运行 JDK 分离**：`--java-home`（或配置 `javaHome`）是 L2/L3 运行 JDK，也默认用于构建；若项目在 JDK 8 运行但 pom 用 `<release>8</release>`（需要 JDK 9+ 编译），用 `--build-java-home`/`buildJavaHome` 指定构建 JDK，避免 `Fatal error compiling: 无效的标记: --release`。
- **多模块 Maven**：项目根 `.liven.json` 写 `{"module": "app"}`（或 `--module app`）；CLI 用 `-pl app -am` 构建并合并兄弟模块 `target/classes` 到 publish。Windows + Maven 多模块（单层聚合）已纳入 tested，`liven start` 会自动选 L1，无需 `--allow-experimental`；非 JBR21 的多模块 L1 与 Gradle 仍为 experimental（Gradle 路径尚未实测）。
- **端口/上下文路径**：默认解析 `application.properties|yml` 与启动日志；需要覆盖时传 `--port`、`--context-path` 或写配置。随机端口（`server.port=0`）会从日志解析。
- **就绪判断**：Spring Boot 等待 `Started ... in ... seconds` / `Tomcat started on port` / `Netty started on port`；非 Web 或自定义启动日志用 `readyPattern`。
- **会话互斥**：已运行会话再次 `start` 返回 `already_running`（exit 2），用 `apply`/`restart`/`stop`。
- 不要用于生产/远程部署；不要为了让热替换“看起来成功”而伪造 L1 证据或跳过行为验证。

## 渐进披露

- `references/tiers.md` — L1/L2/L3 机制、能力边界、预检规则、各 status 精确定义与失败回退
- `references/compat-matrix.md` — 已验证 JDK/JBR/Boot 组合、阻塞条件、配置字段与 setup 细节
- `references/troubleshooting.md` — 常见错误（canary 超时、agent 未就绪、dirty、maven/JDK 8 编译、端口占用、多模块）与处理
