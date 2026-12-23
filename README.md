# liven

在 agent 对话中启动 Java / Spring Boot 项目并做热替换的本地开发工具（CLI + Skill）。当前版本：**V1.0.0**（由 Phase 0 事实验证推进到可日常使用的完整 CLI）。

目标工作流：

1. 由 agent 运行 `liven doctor` 判断项目可用的热替换层级；
2. `liven start` 编译、隔离发布并启动项目；
3. 小改动后运行 `liven apply` 热替换；无法热替换时返回 `restart_required`，按需 `liven restart`；
4. 用 `liven verify` / HTTP 请求验证实际行为。

## 环境与系统要求

| 项 | 要求 |
|---|---|
| 操作系统 | 当前仅在 **Windows** 实测（PowerShell / cmd）；Linux、macOS 未验证 |
| 构建 CLI | JDK 21（`cli/build.ps1` 构建出 Java 8 兼容字节码的 `liven.jar`） |
| 项目构建 | Maven（已测试，含单层多模块聚合）；Gradle 路径已实现但未实测（experimental） |
| 项目运行 | L2 / L3：标准 JDK 8 / 17 / 21；L1：JBR 17 / 21 / 25 + HotSwapAgent 2.0.5 |
| 使用场景 | 本地开发；不涉及远程部署、容器、Kubernetes 或生产环境 |

## 安装

### Agent Skill（推荐，一条命令）

仓库包含自包含的 `skills/liven/`，内置 `bin/liven.jar`，无需本地构建：

```bash
npx skills add Lan-zk/liven --skill liven
```

按提示选择目标 agent（Claude Code、Codex、Pi 等）。安装后 agent 直接调用 skill 内的 `liven` CLI；L2/L3 不需要额外工具，L1 可按需执行一次 `liven setup --jbr-home <JBR 目录> --hsa-jar <hotswap-agent-2.0.5.jar>` 注册 JBR 与 HotSwapAgent。

### Claude Code 插件

```text
/plugin marketplace add Lan-zk/liven
/plugin install liven@liven
```

### 手动安装

把 `skills/liven/` 复制到 agent 的 skills 目录（如 `~/.claude/skills/` 或 `.agents/skills/`）。skill 内的 `liven.cmd` / `liven.sh` 会优先使用同目录的 `liven.jar`。

## 从源码构建 CLI（开发）

前置：JDK 21 用于构建 CLI（产物为 Java 8 兼容字节码）；项目需要 Maven 或 Gradle；JBR 与 HotSwapAgent 由 `liven setup` 注册。构建会自动把 jar 同步到 `skills/liven/bin/liven.jar`；`-Install` 额外安装全局入口到 `~/.liven/bin/`。

```bash
# 在仓库根目录构建；-Install 会安装到 ~/.liven/bin/liven.jar 并生成 liven.cmd / liven.sh
powershell -NoProfile -ExecutionPolicy Bypass -File cli/build.ps1 -Install

# 注册 JBR 与 HotSwapAgent（只需一次；路径按本机实际位置）
liven setup --jbr-home <JBR 目录> --hsa-jar <hotswap-agent-2.0.5.jar>
liven setup                # 查看已登记工具
```

- HotSwapAgent 固定 2.0.5（SHA-256 `85c1e1bea360303dabbc66e4a75e2de7630da5db401edbf3aaddb200bf970f77`）。
- L1 需要 JBR（JetBrains Runtime）17/21/25 与 `-XX:+AllowEnhancedClassRedefinition`；`setup` 会校验并把 HSA jar 放到 `<JBR>/lib/hotswap/hotswap-agent.jar`。
- 没有 JBR 时仍可使用 L2（自研 Java agent，标准 JDK 8/17/21）和 L3（重启）。

## 快速开始

```bash
cd <项目目录>
liven doctor            # 推荐层级、工具链组合、阻塞项与警告
liven start             # 编译 → 发布 → 启动 → L1 canary / L2 agent 校验
liven verify --url http://127.0.0.1:8080/hello --expect v1

# 修改方法体后
liven apply             # L1: triggered（需行为验证）；L2: applied
liven verify --url http://127.0.0.1:8080/hello --expect v2

# 结构性/资源/删除等变更返回 restart_required（exit 4）
liven restart           # 复用已发布产物重启；--build 可先重新编译
liven status
liven logs --lines 80   # --agent 看 HSA 日志；--err 看 stderr
liven stop
```

所有命令（除 `logs` 与 `help`）向 stdout 输出单行 JSON；诊断信息、构建日志与状态在 JSON 字段中返回。

## 命令

| 命令 | 说明 |
|---|---|
| `doctor` | 检测构建工具、主类、JDK/JBR/HSA、Spring Boot 版本，评估 L1/L2/L3 可用性与推荐层级；无可用层级返回 exit 2 |
| `setup` | 注册 JBR（`~/.liven/tools/jbr/<major>/path.txt` 指针）与 HSA（`~/.liven/tools/hsa/<version>/hotswap-agent.jar`）；`--jbr-home`、`--hsa-jar` 可组合使用 |
| `start` | 编译、全量同步 publish、按层级启动并等待就绪；L1 执行 canary，L2 校验 agent；auto 模式下运行期失败会按 L1→L2→L3 回退 |
| `apply` | 增量编译 → 与 publish 哈希比对 → 按层级预检/热替换；`--auto-restart` 可在需要重启时自动重启；`--force` 跳过 dirty 会话保护 |
| `restart` | 停止并重启会话（默认复用上次 publish 与 classpath；`--build` 先编译并重新全量同步；`--layer` 可切换层级） |
| `stop` | 停止会话进程并清理会话文件 |
| `status` | 会话状态、pid、port、baseUrl、dirty、canary、lastApply、fallbacks；L2 附加 agentStatus |
| `logs` | 打印应用日志尾部（`--lines N`、`--err`、`--agent`、`--stream`） |
| `verify` | 检查进程、端口、agent（L1 启动标记 / L2 控制端口）、可选 `healthUrl`、`--url` 与 `--expect` |

### 退出码

| 码 | 含义 |
|---|---|
| 0 | 成功（`started` / `triggered` / `applied` / `no_changes` / `stopped` / `verified`） |
| 2 | 用法 / 配置 / 层级不可用 / 已在运行 |
| 3 | 编译失败、启动失败、验证失败、无会话、会话进程不在运行 |
| 4 | `restart_required` / `partial` / `rejected`（变更未完整热替换，需要重启） |
| 5 | 锁 / 状态 / agent 通信等基础设施错误 |

### apply 状态

| status | 含义 | nextAction |
|---|---|---|
| `no_changes` | 编译产物与 publish 无差异 | none |
| `compile_error` | 编译失败；publish 未被改动 | 修复后重试 |
| `applied` | L2 `redefineClasses` 全部成功；或 `--auto-restart` 完成了重启 | verify_behavior |
| `triggered` | L1 已发布并观察到 HSA `Reloading` / `add new spring bean` 证据（或新增类未加载）；L2 仅未加载类时发布新字节 | verify_behavior |
| `partial` | L2 部分类成功、部分失败；会话标记 dirty | liven restart |
| `rejected` | agent/JVM 拒绝重定义；会话标记 dirty | liven restart |
| `restart_required` | 层级/变更类型不支持热替换（删除、资源、层级、`<clinit>`、L2 结构变更等），新字节已写入 publish；会话标记 dirty | liven restart |
| `session_error` | L2 agent 不可达或状态错误 | liven restart |
| `no_changes` 之外不会自动 restart | 默认需显式 `restart`；`--auto-restart` 或 `.liven.json` 的 `autoRestartOnUnsupported` 可开启自动重启 | |

## 三层策略

| 层 | 机制 | 适用 | 能力 | 限制 |
|---|---|---|---|---|
| **L1** | JBR `AllowEnhancedClassRedefinition` + HotSwapAgent 2.0.5（fatjar、`-DautoHotswap=true`） | 已测试组合（见下表）；需要 JBR 与 HSA | 方法体、新增类/Bean、字段/方法/接口增删、Spring 元数据（部分） | 不支持删除类/资源、父类或接口切换、静态初始化器语义、已有 Bean 新增 `@Transactional` 等代理级变更；成功日志不可靠，只能看触发证据 + 行为验证 |
| **L2** | 自研 Java agent（Java 8 字节码，回环 token 控制端口，`Instrumentation.redefineClasses`） | 标准 JDK 8/17/21，无需 JBR | 仅方法体（含 L2 预检确认：字段/方法/注解/父类/接口/`<clinit>` 不变） | 不处理结构、注解、新增类、删除、资源；不可用时 fail-open，不阻止应用启动 |
| **L3** | 停止 + 重启 | 所有项目兜底 | 任意变更（重启生效） | 非热替换 |

层级选择：`layer=auto` 时按“L1（tested；或 experimental 且 `allowExperimental`）→ L2 → L3”选择；显式 `--layer` 不做回退，不可用直接报错（exit 2）。多模块 Maven 已纳入 tested；Gradle 仍标记为 experimental（见下）。

### 已验证组合（Windows，2026-12-23）

| 组合 | L1 | L2 | L3 |
|---|---|---|---|
| JBR 21 + Boot 2.7.18（release 8/17） | tested（方法体、新 Bean、层级拒绝、canary） | tested | tested |
| JBR 21 + Boot 3.2.12（多模块 Maven） | tested（方法体、新 Bean、canary、多模块） | tested（方法体、多模块） | tested |
| JBR 21 + Boot 3.5.0 | tested（方法体、新控制器、结构预检、多模块） | tested（JDK 8/17/21，多模块含公共模块变更） | tested |
| JBR 21 + Boot 4.0.1 | tested（方法体） | tested | tested |
| JBR 17.0.14 + Boot 3.5.0 | tested | - | - |
| JBR 25.0.5.1 + Boot 3.5.0 | tested | - | - |
| 标准 JDK 8 / 17 / 21 + Boot 2.7/3.5 | - | tested（方法体、结构预检、`--auto-restart`） | tested |

- L1 只对上述已实测组合标记 `tested`；其他 JDK/Boot 组合为 `experimental`，需要 `allowExperimental`（CLI `--allow-experimental` 或配置项）。
- 已知阻塞组合：Spring Boot 1.x、Boot 2.x + JBR 25、JBR < 17、JBR 未开启 enhanced redefinition。
- 多模块 Maven（单层聚合，`module` + `-pl -am`）已纳入 `tested`：夹具 `common` + `app`（Boot 3.5.0）与真实多模块项目（Boot 3.2.12，JDK21/JBR21）均验证了 L1/L2 修改应用模块与公共/依赖模块生效；Windows + Maven 多模块可直接 `liven start` 自动选 L1，无需 `--allow-experimental`。多级嵌套或非 JBR21 的多模块 L1 仍为 `experimental`。
- Gradle 构建路径已实现（`classes` + init script 输出 runtimeClasspath），本机无 Gradle 未实测，标记 `experimental`。

## 配置 `.liven.json`

放在项目根或启动模块根（根配置与模块配置合并，模块覆盖根；兼容读取旧 `.hotdev.json`，`.liven.json` 优先）；CLI 选项优先。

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
  "hsaJar": "<hotswap-agent.jar>",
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
  "startTimeoutSec": 120,
  "reloadTimeoutMs": 10000,
  "springReloadDelayMs": 1600,
  "autoRestartOnUnsupported": false
}
```

常用 CLI 覆盖：`--project`、`--module`、`--layer auto|L1|L2|L3`、`--allow-experimental`、`--main-class`、`--java-home`、`--build-java-home`、`--jbr-home`、`--hsa-jar`、`--port`、`--context-path`、`--health-url`、`--ready-pattern`、`--maven-arg`（可重复）、`--jvm-arg`、`--program-arg`、`--extra-classpath`、`--auto-restart`、`--force`、`--build`（restart）。

- `javaHome` 同时是 L2/L3 的运行 JDK 与默认构建 JDK；当项目需要 JDK 8 运行时但 pom 使用 `--release 8` 编译时，用 `buildJavaHome` 单独指定 JDK 9+ 构建 JDK。
- 端口与 context-path 默认从 `src/main/resources/application.properties|yml` 和启动日志解析；`port` 配置会追加 `--server.port=<port>`。
- 配置合并为浅覆盖 + 数组去重追加；`env` 按键合并。

## 状态、日志与安全

- 状态目录：`~/.liven/projects/<sha1(realpath(projectRoot) + "::" + module)[:16]>/`
  - `publish/`：隔离发布目录，作为应用 classpath 第一项；编译失败不会触碰它
  - `session.json`、`lock`、`cp.txt`、`app.log`、`app.err.log`、`hotswap-agent.log`
  - L2：`agent-config.properties`（token/root；token 不进入命令行）与 `agent-handshake.properties`（随机回环端口）
- 写操作（start/apply/restart/stop/setup）使用目录内文件锁，并发执行返回 exit 5。
- L2 agent 只监听 `127.0.0.1` 随机端口；每次启动随机 token 鉴权；类名严格校验，路径必须在 publish root 内；bootstrap 类与 CodeSource 不在 root 的类被拒绝。
- L1 HSA `LOGFILE` 每次启动重置，日志同时输出到 `app.log`。

## 关键设计

详见 [`docs/DESIGN.md`](docs/DESIGN.md)。要点：

- **publish 隔离**：编译输出先到 `target/classes`（Gradle 为 `build/classes/...`），CLI 仅在编译成功后按哈希增量同步到 `publish/`；Maven 编译失败会清空 `target/classes`，因此绝不直接挂载它。多模块 Maven 会把本模块与兄弟模块的 `target/classes` 合并进 publish（本模块优先）。
- **按层预检**：L1 预检层级/类修饰符/静态初始化器变更；L2 用自研 classfile 解析器比较旧/新字节码，仅方法体变更放行，其余直接 `restart_required`；L2 agent 在 JVM 内再用反射做结构复核与 `redefineClasses`。
- **L1 可观测性**：启动后 touch 主类文件执行 canary，等待 HSA `Reloading classes [主类] (autoHotswap)`；apply 记录“触发证据”（`Reloading`、`add new spring bean`）与 HSA 错误行，不把触发日志当作成功，最终交付语义是 `triggered + verify_behavior`。
- **失败保护**：L2 agent premain fail-open；会话 dirty 后默认拒绝继续 apply（除非 `--force` 或 `--auto-restart`）；编译失败 publish 不变。

## 目录

- `skills/liven/` — 可分发的自包含 Agent Skill（`SKILL.md`、`references/`、`bin/liven.cmd`、`bin/liven.sh`、`bin/liven.jar`）
- `.claude-plugin/` — Claude Code 插件市场与插件清单
- `cli/` — V1 CLI 与 L2 agent 源码、构建脚本（`cli/build.ps1`）
- `docs/DESIGN.md` — V1 设计、协议与边界
- `phase0/` — Phase 0 事实钉死实验、证据与夹具
  - `phase0/fixtures/boot27-hello`、`boot27-java8`、`boot35-hello`、`boot40-hello` — 单模块 Maven 夹具
  - `phase0/fixtures/multi-module` — 多模块聚合夹具（`common` + `app`）
  - `phase0/l2-prototype/` — 早期 L2 原型（仅历史参考）
- `tools/`（gitignore）— 本地 JBR / HSA 二进制

## V1 已知限制

- L1/L2 的“成功”最终都需要行为验证；CLI 不替代业务断言（`verify --url --expect` 提供最小检查）。
- 已有 Spring Bean 增加 `@Transactional`/代理级变更、删除类/资源、资源文件变更、父类/接口切换、静态初始化器变更需要重启（CLI 会返回 `restart_required`）。
- L1 仅对已验证组合自动启用；未验证的 JDK/Boot 组合需要显式 `allowExperimental`。
- Gradle 构建路径未在本机实测；多模块仅验证单层 Maven 聚合（含 Boot 3.2.12 真实项目与 Boot 3.5 夹具），多级嵌套/上层聚合未验证。
- 非 Windows 平台路径与实现按 POSIX 编写但未实测（doctor 标记 experimental 警告）。
- 不涉及远程部署、容器、Kubernetes 或生产环境。
