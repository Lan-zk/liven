---
name: liven
license: MIT
description: 在 agent 对话里启动本地 Java/Spring Boot 项目并做代码热替换（不重启服务）：用 liven doctor/setup/up/apply/watch/restart/verify 管理 L1（JBR + HotSwapAgent）、L2（自研 Java agent，仅方法体）、L3（重启）。适用于本地开发启动服务、小改动后想立刻生效、跨会话复用已启动服务、或需要判断某类改动能否热替换；不用于远程部署、容器或生产环境。
---

# liven

用 `liven` CLI 把“启动项目 + 修改后热替换 + 行为验证”变成可重复流程。所有机器命令向 stdout 输出单行 JSON（`logs`/`watch`/`help` 除外）；按 `exitCode` 与 `status` 分支，不要靠“进程还活着”假定变更已生效。

## CLI 入口

优先使用本 skill 目录的包装脚本（优先使用同目录 `bin/liven.jar`，不存在时回退到 `~/.liven/bin/liven.jar`）：

- PowerShell：`& "<skill-dir>\bin\liven.cmd" <command> ...`
- Bash：`"<skill-dir>/bin/liven.sh" <command> ...`
- 也可直接 `java -jar <skill-dir>/bin/liven.jar ...`（或 `~/.liven/bin/liven.jar`）

随 skill 分发的 `skills/liven/` 已内置 `bin/liven.jar`，无需本地构建；若两处都找不到 jar，再考虑安装：`npx skills add Lan-zk/liven --skill liven`，或在 liven 仓库执行 `powershell -NoProfile -ExecutionPolicy Bypass -File cli/build.ps1 -Install` / `bash cli/build.sh --install`（构建需 JDK 21）。不要临时用 Playwright/其他脚本替代。

## 标准流程

1. **探测**：在项目根目录运行 `liven doctor --project <dir>`（可加配置参数，如 `--maven-arg`；加 `--verbose` 查看各层 capabilities 与完整 combo）。
   - 看 `recommendedLayer`、`supportLevel`、`combo`、`layers.L1/L2/L3` 的 `available/blockers/warnings`。
   - `ok=false`（exit 2）：按 blockers 处理——缺 JBR/HSA 先运行 `liven setup`（自动发现 JBR、下载并校验 HSA 2.0.5；可 `--offline` 或 `--jbr-home`/`--hsa-jar` 手动指定），或改用 L2/L3；未验证组合需显式 `--layer` + `--allow-experimental`。
   - 项目有特殊构建参数/端口或验证方式时，写入项目根 `.liven.json`（`module`、`mavenArgs`、`port`、`verifyUrl`/`verifyExpect`/`verifyCommand` 等）；也可用 `.liven.local.json` 放机器本地配置（建议 gitignore），`liven config` 查看合并结果，`liven init` 生成最小配置。兼容读取旧 `.hotdev.json`。

2. **启动（幂等）**：`liven up --project <dir>`。
   - 已有存活会话：直接返回 `status=running`、`reused:true` 与 `layer/pid/port/baseUrl`，不重启不重编——跨 agent 会话优先用 `up`。
   - 启动中：返回 `status=starting`、`reused:true`；用 `liven status --project <dir> --wait --timeout 180` 等待结果。
   - 长构建/长启动建议 `liven up --project <dir> --detach`（别名 `--no-wait`）：立即返回 `starting` 与 `progressFile`/`workerLog`，随后 `status --wait`；同步启动时 stderr 每 5 秒有 `[liven] waiting_ready: ...` 进度，不会静默卡住。
   - 成功（exit 0）：记住 `layer`、`pid`、`baseUrl`、`port`、`contextPath`、`warnings`；若走 auto 回退到 L2/L3，向用户说明原因。L1 会做 canary；L2 会握手自研 agent；L3 仅启动。
   - `port_in_use`（exit 2）：返回占用进程 `occupant` 与 `nextAction`；不要自行杀未知进程——向用户确认停止占用进程，或传 `--port <other>` / `liven stop` 结束已有会话。
   - 失败（exit 3，`status=compile_error/start_failed`）：读 JSON 里的 `buildOutput`（完整日志在 `buildLog` 路径）/`logTail`/`failures`/`phase` 修复后重试。

3. **修改后应用**：编辑源码后运行 `liven apply --project <dir> --verify`（配置了 `verifyUrl`/`verifyExpect` 或 `verifyCommand` 时一步完成热替换 + 行为验证）：

   | status | exit | 处理 |
   |---|---|---|
   | `no_changes` | 0 | 无变化；加 `--verify` 仍会执行验证 |
   | `compile_error` | 3 | publish 未变（`publishUntouched:true`）；读 `buildLog`/`buildOutput` 修复后再次 `apply` |
   | `applied` | 0 | 已热替换（L2 `redefineClasses` 成功，或自动重启完成）；确认接口/行为 |
   | `triggered` | 0 | L1 已触发 HSA / L2 类尚未加载；**必须验证行为**（见下） |
   | `restart_required` | 4 | 变更超出当前层能力（`category` 给出原因：`hierarchy_change`、`structural_change`、`static_initializer_change`、`delete_or_rename`、`resource_change`、`dirty_session`、`layer_restart_only` 等）。新字节已写入 publish；运行 `liven restart --project <dir>`，随后验证 |
   | `partial` / `rejected` | 4 | 部分或全部类被拒绝；会话标记 dirty；运行 `liven restart` |
   | `session_error` | 5 | agent 不可达/状态异常；先 `liven status`，必要时 `liven restart` |
   | `verify_failed` | 3 | `--verify` 时热替换本身成功（保留 `applyStatus`）但行为验证失败；查看 `verification.checks` 与日志，修复后重新 apply/verify |

   - `apply` 默认不自动重启；需要一步完成时可加 `--auto-restart`（或配置 `autoRestartOnUnsupported`）；dirty 会话默认返回 `restart_required(dirty_session)`（保护机制，先 `restart`，或 `--force`/`--auto-restart`）。
   - L1 的 `triggered` **不是成功证明**：HSA 日志只有触发行，没有成功行。不要向用户声称“已生效”，必须用 `--verify` 或 HTTP 验证实际行为。

4. **验证行为**：
   - 首选把项目验证写进配置：`verifyUrl` + `verifyExpect`（响应体包含断言文本）和/或 `verifyCommand`（退出码 0 通过；可用环境变量 `LIVEN_BASE_URL`/`LIVEN_PORT`/`LIVEN_PID`/`LIVEN_LAYER`/`LIVEN_SESSION_FILE`/`LIVEN_APP_LOG`/`LIVEN_MODULE_DIR`），之后直接 `liven verify --project <dir>` 或 `liven apply --verify`。
   - 临时验证：`liven verify --project <dir> --url http://127.0.0.1:<port><path> --expect <期望文本>`，或 `--verify-command "<cmd>"`。
   - `verify` 同时检查进程存活、端口、层健康（L1 启动标记 / L2 agent STATUS）、健康检查/HTTP 断言/自定义命令；`status=verified`（exit 0）才算通过。未配置行为检查时会有 `no_behavior_check_configured` 警告。
   - 验证失败时：`liven logs --lines 100`（或 `--err`、`--agent`）看启动/重载错误；必要时 `liven restart` 后再验证。

5. **可选自动应用**：`liven watch --project <dir>` 轮询源码/资源变化，debounce 后自动 `apply`，stdout 输出 NDJSON 事件（`watch_started`/`change`/`apply_result`/`watch_stopped`）；可加 `--verify`、`--once`、`--interval`、`--debounce`；编译失败不会退出。需要先有存活会话。

6. **收尾**：工作结束时或用户要求时 `liven stop --project <dir>`。状态与日志在 `~/.liven/projects/<key>/`（`publish/`、`session.json`、`progress.json`、`app.log`、`build.log`、`hotswap-agent.log`），不要手工修改或删除其中的 publish。

## 配置与常见注意点

- **配置分层**：全局 `~/.liven/config.json` → 项目根 `.liven.json`（兼容 `.hotdev.json`）→ 模块 `.liven.json` → 根/模块 `.liven.local.json` → CLI；标量覆盖、数组追加去重、`env` 合并。`liven config` 可查看来源与生效值。
- **构建 JDK 与运行 JDK 分离**：`--java-home`（或 `javaHome`）是 L2/L3 运行 JDK，也默认用于构建；JDK 8 运行 + `<release>8</release>` 编译时用 `--build-java-home`/`buildJavaHome` 指定 JDK 9+ 构建 JDK。
- **构建工具**：自动发现 `mvnw`/`gradlew` wrapper 与 `.mvn/maven.config`；Maven 与 Gradle 单/多项目均纳入 tested（L2/L3，Windows/Linux）。多模块在项目根配置 `module`（支持嵌套路径如 `platform/app`）；公共/依赖模块的源码变更同样进入 publish 与 watch 范围。
- **L1 启用条件**：Windows + Maven；JBR21 + Boot 2.7/3.2/3.5/4.0，或 JBR17/25 + Boot 3.5；多模块仅单层聚合且 JBR21。其余无阻塞组合为 experimental，需 `--allow-experimental`；Gradle/嵌套/Linux 的 L1 仍为 experimental。
- **端口/上下文路径**：默认解析 `application.properties|yml` 与启动日志（Spring 未配置默认 8080 并预检冲突）；需要覆盖时传 `--port`、`--context-path` 或写配置。随机端口（`server.port=0`）会从日志解析。
- **就绪判断**：Spring Boot 等待 `Started ... in ... seconds` / `Tomcat started on port` / `Netty started on port`；非 Web 或自定义启动日志用 `readyPattern`。
- **会话互斥**：`start` 在已有存活会话时返回 `already_running`（exit 2）；日常优先 `up`（幂等复用）与 `apply`。
- **输出**：默认紧凑 JSON；需要完整 capabilities/combo 时加 `--verbose`。
- 不要用于生产/远程部署；不要为了让热替换“看起来成功”而伪造 L1 证据或跳过行为验证。

## 渐进披露

- `references/tiers.md` — L1/L2/L3 机制、能力边界、预检规则、各 status 精确定义、`--verify` 与失败回退
- `references/compat-matrix.md` — 已验证 JDK/JBR/Boot/构建工具/平台组合、阻塞条件、配置分层与字段、setup 细节
- `references/troubleshooting.md` — 常见错误（canary 超时、agent 未就绪、dirty、maven/JDK 8 编译、端口占用、长启动、watch、多模块/Gradle）与处理
