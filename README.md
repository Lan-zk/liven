# liven

在 agent 对话中启动 Java / Spring Boot 项目并做本地热替换的工具（CLI + Agent Skill）。当前版本：**V1.1.0**。

目标工作流：

1. `liven doctor` 判断项目可用的热替换层级与工具链组合；
2. `liven up` 幂等启动（已有存活会话直接复用，可跨 agent 会话）；长启动可 `--detach` 后用 `status --wait` 观察进度；
3. 小改动后 `liven apply --verify` 热替换并验证行为；无法热替换时返回 `restart_required`，按需 `restart`；
4. 可选 `liven watch` 监听源码/资源变化自动 apply。

## V1.1 新增能力（P0 / P1）

- **`up` 幂等启动与跨会话复用**：会话存活时直接返回 `reused:true` 与 pid/baseUrl；`up --detach`（别名 `--no-wait`）后台启动，`status --wait --timeout N` 轮询直到 `running` 或 `start_failed`。
- **配置分层**：全局 `~/.liven/config.json` → 项目根 `.liven.json`（兼容 `.hotdev.json`）→ 模块 `.liven.json` → 根/模块 `.liven.local.json` → CLI；标量覆盖、数组追加去重、`env` 合并。`liven config` 查看生效配置，`liven init` 生成最小配置。
- **工具自动准备**：`liven setup` 自动发现本机 JBR 并注册；缺失 HSA 2.0.5 时自动从 Maven Central 下载并校验 SHA-256（支持 `--offline`/`--force`/`--jbr-home`/`--hsa-jar`）。
- **构建工具完善**：自动发现 `mvnw`/`gradlew` wrapper 与 `.mvn/maven.config`；支持嵌套 Maven 聚合模块、Gradle 单/多项目；Gradle 已实测并纳入 `tested`（Windows/Linux，L2/L3）。
- **输出瘦身与长启动可观测**：默认紧凑 JSON（`--verbose` 查看完整 combo/capabilities）；stderr 每 5 秒输出进度并写 `progress.json`；完整构建日志写 `build.log`，失败只回传截断片段。
- **端口冲突检测**：启动前检测目标端口，返回 `port_in_use`、占用进程 `occupant` 与处理建议（不自动杀进程）。
- **合并验证**：`apply --verify` 在热替换后自动执行验证；支持项目配置 `verifyUrl`/`verifyExpect` 与任意 `verifyCommand`。
- **`watch` 自动应用**：轮询源码/资源变化，debounce 后自动 apply，输出 NDJSON 事件流；编译失败不退出。
- **跨平台**：Windows 与 Linux（WSL Ubuntu）完整 smoke 通过；新增跨平台 `cli/build.sh`、`tests/smoke.sh` 与 GitHub Actions CI（Windows/Ubuntu/macOS）。

## 环境与系统要求

| 项 | 要求 |
|---|---|
| 操作系统 | **Windows**（PowerShell / Git Bash）与 **Linux** 已实测；macOS 已提供构建/测试脚本与 CI 配置，尚未本地实测 |
| 构建 CLI | JDK 21（`cli/build.ps1` 或 `cli/build.sh`，产物为 Java 8 兼容字节码的 `liven.jar`） |
| 项目构建 | Maven（单模块、单层/嵌套多模块聚合）与 Gradle（8.10.2 实测，单项目与多项目）均纳入 `tested` |
| 项目运行 | L2 / L3：标准 JDK 8 / 17 / 21；L1：JBR 17 / 21 / 25 + HotSwapAgent 2.0.5（当前仅 Windows + Maven 实测） |
| 使用场景 | 本地开发；不涉及远程部署、容器、Kubernetes 或生产环境 |

## 安装

### Agent Skill（推荐）

仓库包含自包含的 `skills/liven/`，内置 `bin/liven.jar`，无需本地构建：

```bash
npx skills add Lan-zk/liven --skill liven
```

按提示选择目标 agent（Claude Code、Codex、Pi 等）。安装后 agent 直接调用 skill 内的 `liven` CLI。

### Claude Code 插件

```text
/plugin marketplace add Lan-zk/liven
/plugin install liven@liven
```

### 手动安装

把 `skills/liven/` 复制到 agent 的 skills 目录（如 `~/.claude/skills/` 或 `.agents/skills/`）。skill 内的 `liven.cmd` / `liven.sh` 优先使用同目录的 `liven.jar`。

## 从源码构建 CLI

前置：JDK 21 用于构建 CLI；运行项目需要 Maven 或 Gradle。构建会自动把 jar 同步到 `skills/liven/bin/liven.jar`；`--install` 额外安装全局入口到 `~/.liven/bin/`。

```bash
# Windows（PowerShell）
powershell -NoProfile -ExecutionPolicy Bypass -File cli/build.ps1 -Install

# Git Bash / Linux / macOS
bash cli/build.sh --install

# 工具链自动准备（发现 JBR、下载并校验 HSA 2.0.5）
liven setup
liven setup --offline            # 不联网，仅检查/登记现有工具
liven setup --jbr-home <JBR目录> --hsa-jar <hotswap-agent.jar>
```

- HotSwapAgent 固定 2.0.5（SHA-256 `85c1e1bea360303dabbc66e4a75e2de7630da5db401edbf3aaddb200bf970f77`），`setup` 下载后会校验摘要。
- L1 需要 JBR 17/21/25 与 `-XX:+AllowEnhancedClassRedefinition`；`setup` 会校验并把 HSA 放入 `<JBR>/lib/hotswap/hotswap-agent.jar`。
- 没有 JBR 时仍可使用 L2（自研 Java agent，标准 JDK 8/17/21）和 L3（重启）。

## 快速开始

```bash
cd <项目目录>
liven init               # 可选：生成最小 .liven.json（已有则跳过，--force 覆盖）
liven config             # 查看分层合并后的生效配置
liven doctor             # 推荐层级、工具链组合、阻塞项与警告（--verbose 看完整能力/各层）
liven up                 # 幂等启动；已有存活会话直接复用
liven up --detach        # 长构建/长启动：后台启动，随后 status --wait
liven status --wait --timeout 180

# 修改方法体后：热替换 + 行为验证一步完成
liven apply --verify --verify-url http://127.0.0.1:18090/hello --verify-expect v2

# 或先 apply 再单独 verify（配置了 verifyUrl/verifyCommand 时可省略参数）
liven apply
liven verify --url http://127.0.0.1:8080/hello --expect v2

# 结构性/资源/删除等变更返回 restart_required（exit 4）
liven restart

# 可选：保存即自动 apply（NDJSON 事件）
liven watch --verify --verify-expect v3

liven status
liven logs --lines 80    # --err 看 stderr；--agent 看 HSA 日志；--stream 持续跟随
liven stop
```

所有命令（除 `logs`、`watch`、`help`）向 stdout 输出单行 JSON；默认裁剪空数组与冗长字段，`--verbose` 返回完整内容。诊断进度写到 stderr。

## 命令

| 命令 | 说明 |
|---|---|
| `doctor` | 检测构建工具、主类、JDK/JBR/HSA、Spring Boot 版本，评估 L1/L2/L3 可用性与推荐层级；无可用层级返回 exit 2 |
| `setup` | 自动发现并注册 JBR、自动下载校验 HSA 2.0.5；也可 `--jbr-home`/`--hsa-jar` 手动注册；`--offline` 不联网、`--force` 强制重下 |
| `init` | 在项目根生成最小 `.liven.json`（探测 module/mainClass）；不覆盖已有配置（`--force` 覆盖） |
| `config` | 显示配置来源文件与分层合并后的生效值 |
| `up` | 幂等启动：会话存活返回 `running` + `reused:true`；启动中返回 `starting` + `reused:true`；否则同 `start`（可 `--detach`/`--no-wait`） |
| `start` | 编译、全量同步 publish、按层级启动并等待就绪；L1 执行 canary，L2 校验 agent；auto 模式运行期失败按 L1→L2→L3 回退；已有会话返回 `already_running`（exit 2） |
| `apply` | 增量编译 → 与 publish 哈希比对 → 按层级预检/热替换；`--verify` 热替换后自动验证；`--auto-restart` 需重启时自动重启；`--force` 跳过 dirty 保护 |
| `watch` | 监听源码/资源变化（`--interval`/`--debounce`/`--once`/`--max-applies`），debounce 后自动 `apply`，输出 NDJSON 事件 |
| `restart` | 停止并重启会话（默认复用上次 publish 与 classpath；`--build` 先编译并全量同步；`--layer` 可切换层级） |
| `stop` | 停止会话进程（含正在 detached 启动的 worker/app）并清理会话与进度文件 |
| `status` | 会话状态（`running`/`stale`/`starting`/`start_failed`/`not_started`）、pid、port、baseUrl、dirty、canary、lastApply；`--wait [--timeout N]` 等待启动结束 |
| `logs` | 打印应用日志尾部（`--lines N`、`--err`、`--agent`、`--stream`、`--from-start`） |
| `verify` | 检查进程、端口、层健康（L1 启动标记 / L2 agent STATUS）、`healthUrl`、`verifyUrl`/`verifyExpect`、`verifyCommand`（或 `--url`/`--expect`）；失败 exit 3 |

### 退出码

| 码 | 含义 |
|---|---|
| 0 | 成功（`started`/`running`/`starting`/`triggered`/`applied`/`no_changes`/`stopped`/`verified`） |
| 2 | 用法 / 配置 / 层级不可用 / 已在运行或正在启动 / `port_in_use` |
| 3 | 编译失败、启动失败、验证失败、无会话、会话进程不在运行 |
| 4 | `restart_required` / `partial` / `rejected`（变更未完整热替换，需要重启） |
| 5 | 锁 / 状态 / agent 通信等基础设施错误 |

### apply 状态

| status | 含义 | nextAction |
|---|---|---|
| `no_changes` | 编译产物与 publish 无差异 | none（`--verify` 仍会执行验证） |
| `compile_error` | 编译失败；publish 未被改动；`buildLog` 指向完整日志 | 修复后重试 |
| `applied` | L2 `redefineClasses` 全部成功；或 `--auto-restart` 完成了重启 | verify_behavior（`--verify` 时已自动验证） |
| `triggered` | L1 已发布并观察到 HSA `Reloading` / `add new spring bean` 证据（或新增类未加载）；L2 仅未加载类时发布新字节 | verify_behavior |
| `partial` | L2 部分类成功、部分失败；会话标记 dirty | liven restart |
| `rejected` | agent/JVM 拒绝重定义；会话标记 dirty | liven restart |
| `restart_required` | 层级/变更类型不支持热替换（删除、资源、层级、`<clinit>`、L2 结构变更等），新字节已写入 publish；会话标记 dirty | liven restart |
| `session_error` | L2 agent 不可达或状态错误 | liven restart |
| `verify_failed` | `apply --verify` 的热替换本身成功，但行为验证失败；`applyStatus` 保留原状态，exit 3 | 修复或排查后重新 verify |

`--auto-restart` 或 `.liven.json` 的 `autoRestartOnUnsupported` 可把需重启结果自动转为 `applied`（`confirmation=restart_performed`，保留 `originalStatus`），再执行 `--verify`。

## 验证与行为断言

`verify` 与 `apply --verify` 共用同一套检查：

1. 进程存活（pid + 启动时间）；
2. 监听端口可连接；
3. 层健康（L1 HSA 启动标记 / L2 agent STATUS）；
4. 配置了 `healthUrl`/`verifyUrl` 时 HTTP GET（`verifyExpect` 非空则断言响应体包含该文本）；
5. 配置了 `verifyCommand` 时执行自定义命令（退出码 0 视为通过）。

自定义命令支持字符串或数组（`["npm","run","check"]` 或 `"curl -sf ..."`），工作目录为模块目录，超时 `verifyTimeoutSec`（默认 30），并注入环境变量：`LIVEN_BASE_URL`、`LIVEN_PORT`、`LIVEN_PID`、`LIVEN_LAYER`、`LIVEN_SESSION_FILE`、`LIVEN_APP_LOG`、`LIVEN_MODULE_DIR`。未配置任何行为级检查时仍做基础检查，并返回 `no_behavior_check_configured` 警告。

## watch 自动应用

```bash
liven watch --verify --verify-expect v3
liven watch --once --interval 500 --debounce 800
```

- 监听范围：启动模块与同 reactor 兄弟模块的 `src/main/{java,kotlin,resources,groovy}`、配置的 `watchPaths`、`extraClasspath` 中存在的目录；忽略 `target/`、`build/`、`.git/`、`node_modules/` 等。
- 文件变化后等待 debounce 稳定再调用与 CLI 相同的 apply 流程（透传 `--verify`/`--auto-restart`/`--force` 等）；编译失败不会退出，继续等待下次修改。
- stdout 输出 NDJSON：`watch_started`、`change`、`apply_result`、`watch_stopped`；会话被停止或 `--once` 完成后退出。
- 需要先有存活会话；没有时返回 `not_running`（exit 3，提示 `liven up`）。

## 配置分层

优先级从低到高：

1. 全局 `~/.liven/config.json`（`LIVEN_HOME` 可覆盖根目录）
2. 项目根 `.liven.json`（不存在时兼容读取旧 `.hotdev.json`）
3. 启动模块目录的 `.liven.json`（与项目根配置合并）
4. 项目根 `.liven.local.json`（机器本地，建议 gitignore）
5. 模块目录 `.liven.local.json`
6. CLI 参数（最高优先级）

合并规则：标量后者覆盖；数组追加去重；对象/`env` 按键递归合并。`liven config` 输出 `configFiles` 与生效值。

```json
{
  "module": "app",
  "mainClass": "com.example.app.AppMain",
  "layer": "auto",
  "allowExperimental": false,
  "port": 8080,
  "contextPath": "",
  "healthUrl": "http://127.0.0.1:8080/actuator/health",
  "readyPattern": "Started .* in [0-9.]+ seconds",
  "javaHome": "<runtime JDK>",
  "buildJavaHome": "<build JDK>",
  "jbrHome": "<JBR home>",
  "jbrMajor": "21",
  "hsaJar": "<hotswap-agent.jar>",
  "hsaVersion": "2.0.5",
  "mavenExecutable": "mvn",
  "mavenArgs": ["-s", "<settings.xml>", "-Dmaven.repo.local=<repo>"],
  "gradleExecutable": "gradle",
  "gradleArgs": [],
  "jvmArgs": ["-Xmx1g"],
  "programArgs": [],
  "springProfiles": ["dev"],
  "env": { "KEY": "VALUE" },
  "extraClasspath": [],
  "classRoots": [],
  "verifyUrl": "http://127.0.0.1:8080/hello",
  "verifyExpect": "v1",
  "verifyCommand": ["java", "-version"],
  "verifyTimeoutSec": 30,
  "watchPaths": [],
  "watchIntervalMs": 600,
  "watchDebounceMs": 500,
  "startTimeoutSec": 120,
  "reloadTimeoutMs": 10000,
  "springReloadDelayMs": 1600,
  "autoRestartOnUnsupported": false
}
```

常用 CLI 覆盖：`--project`、`--module`、`--layer auto|L1|L2|L3`、`--allow-experimental`、`--main-class`、`--java-home`、`--build-java-home`、`--jbr-home`、`--jbr-major`、`--hsa-jar`、`--port`、`--context-path`、`--health-url`、`--ready-pattern`、`--maven-arg`（可重复）、`--jvm-arg`、`--program-arg`、`--extra-classpath`、`--verify-url`、`--verify-expect`、`--verify-command`（可重复）、`--verify-timeout`、`--watch-path`、`--interval`/`--watch-interval`、`--debounce`/`--watch-debounce`。

- **构建工具发现**：优先使用项目 wrapper（`mvnw`/`mvnw.cmd`、`gradlew`/`gradlew.bat`），否则 `MAVEN_HOME`/`PATH`；Maven 自动读取项目 `.mvn/maven.config` 并继承 `MAVEN_OPTS`/`MAVEN_ARGS`。
- **构建与运行 JDK 分离**：`javaHome` 是 L2/L3 运行 JDK 并默认用于构建；JDK 8 运行 + `<release>8</release>` 编译时用 `buildJavaHome` 指定 JDK 9+ 构建 JDK。
- **多模块**：`module` 为启动模块相对路径（支持嵌套，如 `platform/app`）；Maven 递归读取 `<modules>` 并合并所有 reactor 模块的 `target/classes`，Gradle 递归扫描子项目构建输出；修改公共/依赖模块源码同样进入 publish 与 watch 范围。
- **端口**：`port` 配置会追加 `--server.port`；否则从 `application.properties|yml` 与启动日志解析；Spring Boot 未显式配置时按 8080 预检冲突。

## 长启动可观测与输出

- 同步 `start`/`up`/`restart`：stderr 每 5 秒打印 `[liven] waiting_ready: elapsed=... last=<最后一行日志>`，同时原子更新状态目录 `progress.json`（phase、elapsedMs、workerPid/appPid）。
- `up --detach` / `start --no-wait`：spawn 后台 `__start-worker`，立即返回 `status=starting` 与 `progressFile`/`workerLog`；随后 `liven status --wait --timeout N` 轮询，启动完成返回 `status=running`，失败返回 `start_failed`（exit 3）。
- 启动中重复 `up` 返回 `starting`/`reused:true`；`start` 返回 `already_starting`（exit 2）；`stop` 可取消正在启动的 worker 与应用进程。
- 构建输出完整写入 `state/build.log`；`compile_error` 返回 `buildLog` 路径与截断后的 `buildOutput`（约 1500 字符）。
- 默认 JSON 裁剪空数组与 `capabilities`/冗长 combo 字段；`--verbose` 输出完整结构。

## 端口冲突

启动前若目标端口已被监听，返回 exit 2：

```json
{"ok":false,"status":"port_in_use","error":"Port 18090 is already in use (pid=1234 name=java.exe)","port":18090,
 "occupant":{"pid":1234,"name":"java.exe"},"nextAction":"stop the process using port 18090 or start liven with --port <other>"}
```

CLI 不会自动杀占用进程：按 `occupant` 提示用户停止现有进程，或用 `--port` 换端口/`liven stop` 结束已有会话。

## 三层策略

| 层 | 机制 | 适用 | 能力 | 限制 |
|---|---|---|---|---|
| **L1** | JBR `AllowEnhancedClassRedefinition` + HotSwapAgent 2.0.5（fatjar、`-DautoHotswap=true`） | 已测试组合；需要 JBR 与 HSA | 方法体、新增类/Bean、字段/方法/接口增删、Spring 元数据（部分） | 不支持删除类/资源、父类或接口切换、静态初始化器语义、已有 Bean 新增 `@Transactional` 等代理级变更；成功日志不可靠，只能看触发证据 + 行为验证 |
| **L2** | 自研 Java agent（Java 8 字节码，回环 token 控制端口，`Instrumentation.redefineClasses`） | 标准 JDK 8/17/21，无需 JBR | 仅方法体（修改类经预检/agent 双重结构比对） | 不处理结构、注解、新增类、删除、资源；不可用时 fail-open，不阻止应用启动 |
| **L3** | 停止 + 重启 | 所有项目兜底 | 任意变更（重启生效） | 非热替换 |

层级选择：`layer=auto` 时按“L1（tested；或 experimental 且 `allowExperimental`）→ L2 → L3”选择；显式 `--layer` 不做回退，不可用直接报错（exit 2）。

### 已验证矩阵（2026-12-23）

| 组合 | L1 | L2 | L3 |
|---|---|---|---|
| JBR 21 + Boot 2.7.18（Maven，release 8/17） | tested（Windows） | tested（Windows/Linux） | tested（Windows/Linux） |
| JBR 21 + Boot 3.2.12（Maven 多模块） | tested（Windows，单层聚合） | tested（Windows/Linux） | tested（Windows/Linux） |
| JBR 21 + Boot 3.5.0 | tested（Windows，Maven 单层多模块） | tested（JDK 8/17/21，Windows/Linux） | tested（Windows/Linux） |
| JBR 21 + Boot 4.0.1 | tested（Windows） | tested | tested |
| JBR 17.0.14 / 25.0.5.1 + Boot 3.5.0 | tested（Windows） | - | - |
| 标准 JDK 8 / 17 / 21 + 无 Spring / Spring Boot | - | tested（Maven/Gradle，单/多模块；含嵌套 Maven） | tested（同左） |

- L1 自动启用条件：Windows + Maven + (JBR21 + Boot 2.7/3.2/3.5/4.0 或 JBR17/25 + Boot 3.5) + 多模块仅单层聚合 + JBR21；其余无阻塞组合为 `experimental`，需要 `--allow-experimental`。
- 已知阻塞组合：Spring Boot 1.x、Boot 2.x + JBR 25、JBR < 17、JBR 未开启 enhanced redefinition。
- L2/L3 `tested`：Windows 与 Linux，Maven/Gradle，单模块、单层/嵌套多模块均实测；macOS 为 `experimental`（`platform_untested` 警告）。
- Gradle 用 8.10.2 在 Windows 与 WSL Ubuntu 实测单项目与多项目（`gradle-plain`、`gradle-multi`；Gradle L1 未实测）。
- 真实多模块项目（Boot 3.2.12，JDK21/JBR21）实测 L1/L2/L3、公共模块变更、新 Bean、长 classpath（Windows `@argfile`）；默认 `liven start` 自动选 L1 且 `supportLevel=tested`。
- 测试夹具位于 `tests/fixtures/`（跨平台纯 Java 无依赖项目）与 `phase0/fixtures/`（Spring Boot/JBR 实验夹具）。

## 状态、日志与安全

- 状态目录：`~/.liven/projects/<sha1(realpath(projectRoot) + "::" + module)[:16]>/`
  - `publish/`：隔离发布目录，作为应用 classpath 第一项；编译失败不会触碰它
  - `session.json`、`lock`、`cp.txt`、`app.log`、`app.err.log`、`hotswap-agent.log`、`build.log`
  - `progress.json`（启动进度）、`worker.log`（detached worker）、`launch-args.txt`（超长命令行时的 `@argfile`）
  - L2：`agent-config.properties`（token/root；token 不进入命令行）与 `agent-handshake.properties`（随机回环端口）
- 写操作（start/apply/restart/stop/setup）使用目录内文件锁，并发执行返回 exit 5。
- L2 agent 监听回环随机端口（兼容 IPv4/IPv6 双栈，校验连接来源为回环）；每次启动随机 token 鉴权；类名严格校验，路径必须在 publish root 内；bootstrap 类与 CodeSource 不在 root 的类被拒绝。
- L1 HSA `LOGFILE` 每次启动重置，日志同时输出到 `app.log`。
- 自定义 `verifyCommand` 与构建参数来自项目配置，只应在可信项目中使用。

## 关键设计

详见 [`docs/DESIGN.md`](docs/DESIGN.md)。要点：

- **publish 隔离**：编译输出先到 `target/classes`/`build/classes`，CLI 仅在编译成功后按哈希增量同步到 `publish/`；Maven 编译失败会清空 `target/classes`，因此绝不直接挂载它。多模块会把本模块与 reactor 内其他模块的构建输出合并进 publish（本模块优先）。
- **按层预检**：L1 预检层级/类修饰符/静态初始化器变更；L2 用自研 classfile 解析器比较旧/新字节码，仅方法体变更放行；L2 agent 在 JVM 内再用反射做结构复核与 `redefineClasses`。
- **L1 可观测性**：启动后 touch 主类文件执行 canary，等待 HSA `Reloading classes [主类] (autoHotswap)`；apply 记录触发证据与 HSA 错误行，不把触发日志当作成功，最终交付语义是 `triggered + verify_behavior`；可用 `--verify` 将行为验证合并进 apply。
- **失败保护**：L2 agent premain fail-open；会话 dirty 后默认拒绝继续 apply（除非 `--force` 或 `--auto-restart`）；编译失败 publish 不变；端口冲突不自动杀进程。
- **跨平台进程识别**：Linux 使用 `/proc/<pid>/stat` 启动 ticks 标识进程，Windows/macOS 用 PID + 启动时间；Linux 终止进程树会递归扫描 ppid；回环连接同时兼容 IPv4/IPv6。

## 目录

- `skills/liven/` — 可分发的自包含 Agent Skill（`SKILL.md`、`references/`、`bin/liven.cmd`、`bin/liven.sh`、`bin/liven.jar`、`LICENSE`）
- `.claude-plugin/` — Claude Code 插件市场与插件清单
- `cli/` — CLI 与 L2 agent 源码、构建脚本（`cli/build.ps1`、`cli/build.sh`）
- `tests/` — 跨平台 smoke 脚本与无依赖 fixtures（Maven/Gradle/嵌套多模块）
- `.github/workflows/ci.yml` — Windows / Ubuntu / macOS smoke CI；`release.yml` — 推送 `v*` 标签时构建 `liven.jar` 与 `liven-skill-<tag>.zip` 并创建 GitHub Release
- `docs/DESIGN.md` — 设计、协议与边界
- `phase0/` — Phase 0 实验、证据与 Spring Boot 夹具（`boot27-hello`、`boot27-java8`、`boot35-hello`、`boot40-hello`、`multi-module`）
- `tools/`（gitignore）— 本地 JBR / HSA / Gradle 二进制

## 已知限制

- L1/L2 的“成功”最终都需要行为验证；配置 `verifyUrl`/`verifyCommand` 或使用 `apply --verify` 可将行为检查固化到流程中。
- 已有 Spring Bean 增加 `@Transactional`/代理级变更、删除类/资源、资源文件变更、父类/接口切换、静态初始化器变更需要重启（CLI 会返回 `restart_required`）。
- L1 仅对已验证组合自动启用；未验证的 JDK/Boot/构建工具组合需要显式 `allowExperimental`。L1 尚未在 Linux/macOS 或 Gradle 项目上实测。
- 多模块 L1 仅验证 Windows + Maven 单层聚合 + JBR21；嵌套 Maven 与 Gradle 多项目当前验证了 L2/L3。
- macOS 运行路径尚未本地实测（CI 已配置）；`init` 的 module/mainClass 探测针对常见单模块/直接子模块布局，结果需人工确认。
- 不涉及远程部署、容器、Kubernetes 或生产环境。

## 许可证

本项目采用 [MIT License](LICENSE)（Copyright © 2026 Lan-zk）。`skills/liven/LICENSE` 随 skill 包一并分发。
