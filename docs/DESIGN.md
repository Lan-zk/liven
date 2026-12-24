# liven 设计（V1.1）

## 目标与边界

面向“agent 在对话中启动并迭代本地 Java/Spring Boot 项目”的工作流：

- agent 能通过统一 CLI 启动项目（自动探测构建工具、主类、端口、JDK/JBR/Boot 组合），并可跨会话幂等复用已启动服务；
- 启动后的方法体等小改动通过 `apply` 热替换，不重启服务；验证与热替换可合并为一步；
- 明确区分“已热替换（L2 applied）”“已触发需行为验证（L1 triggered）”“必须重启（restart_required）”“编译失败（compile_error）”“验证失败（verify_failed）”；
- 无商业授权依赖，只使用开源组件与自研代码；跨 JDK/Boot 版本通过分层兼容；跨 Windows/Linux 运行（macOS 提供脚本与 CI，尚未本地实测）。
- 项目采用 MIT 许可证（根目录 `LICENSE`，随 skill 分发的副本为 `skills/liven/LICENSE`）。

非目标：远程部署、容器/集群、生产热更新、IDE 插件、MCP 服务。

## 分层

| 层 | 组件 | 说明 |
|---|---|---|
| L1 | JBR 17/21/25 + HotSwapAgent 2.0.5 | `-XX:+AllowEnhancedClassRedefinition -XX:HotswapAgent=fatjar -DautoHotswap=true -DLOGFILE=<hsaLog>`；结构增删交付给 JBR，Spring 元数据刷新交付给 HSA 插件 |
| L2 | 自研 Java agent（liven.jar 同时是 CLI 与 `-javaagent`） | Java 8 字节码，零第三方依赖；无 JBR 也可用；只允许方法体变更 |
| L3 | 停止 + 重启 | 任意变更兜底；默认不自动重启 |

选择顺序：显式 `layer` 必须可用且不走回退；`auto` 按推荐层级（L1 → L2 → L3，L1 experimental 需 `allowExperimental`）尝试，运行期失败（如 canary 超时、agent 未就绪）继续尝试后续可用层，并在结果 `fallbacks` 中记录原因。

### 兼容性门槛

- `doctor` 输出 `combo`（OS、构建工具、主类、JDK/JBR/HSA 版本、Boot 版本、模块）与每层 `available/supportLevel/blockers/warnings/capabilities`。
- L1 阻塞：无构建工具/主类、JBR 缺失/非 JBR/不支持 enhanced redefinition/JBR<17、HSA 缺失、Boot 1.x、Boot 2.x + JBR 25。
- L1 `tested`：Windows + Maven；JBR21 + Boot 2.7/3.2/3.5/4.0，或 JBR17/25 + Boot 3.5；多模块仅单层聚合且 JBR21（嵌套多模块 L1 仍为 experimental）。其余无阻塞组合为 `experimental`，需要 `allowExperimental`。
- L2/L3 阻塞：无构建工具/主类、JDK<8。`tested`：Windows 与 Linux；Maven 与 Gradle；单模块、单层/嵌套多模块均纳入。macOS 为 `experimental`（`platform_untested`）。
- 未实测组合不因“看起来兼容”自动放宽：新平台/构建工具组合必须经过实测记录后才能加入 `tested`。

## 命令与状态机

### 幂等启动与后台启动（up / start）

- `up`：若存在存活会话，直接返回 `running`、`reused:true`、`layer/pid/port/baseUrl/contextPath/mainClass/dirty/startedAt`，不重新编译或启动；若存在存活的 detached worker 正在启动（`progress.json` 状态为 `starting` 且 `workerPid` 存活），返回 `starting`、`reused:true`、`pid=workerPid`、`phase`、`elapsedMs` 与 `nextAction=liven status --wait`；否则与 `start` 相同。
- `start`：会话存活返回 `already_running`（exit 2）；已有 detached worker 启动中返回 `already_starting`（exit 2）；不会覆盖正在进行的启动进度。
- `start`/`up` 同步模式阻塞直到就绪或失败；`--detach`（别名 `--no-wait`）改为：
  1. 写入 `progress.json`（status=`starting`，phase=`spawning`）；
  2. spawn `java -jar liven.jar __start-worker <原参数> --project <root> --internal-worker`，工作目录为项目根，stderr/stdout 重定向到 `worker.log`；
  3. 先创建再挂接 workerPid：仅当当前进度仍为 `starting` 时更新 `workerPid`，不覆盖 worker 已经写入的 `done`/`failed`；
  4. 立即返回 `{ok:true,status:"starting",detached:true,pid:workerPid,progressFile,workerLog,nextAction:"liven status --wait"}`。
- `status --wait [--timeout N]`：在 `status=starting` 期间每 500ms 轮询，直到 `running`（exit 0）或 `start_failed`（exit 3）；默认超时 `max(30, startTimeoutSec+15)`。
- `stop` 在无 session 时会读取 `progress.json`，若存在存活的 `workerPid`/`appPid` 则终止进程树并删除进度文件，可取消正在进行的启动。

### 启动流程（startInternal / launchLayer）

1. 进度写入 `preparing`；静态探测（构建工具、主类、端口、JDK/Boot 信息）。
2. **端口预检**：按 `expectedPort()`（配置端口、配置文件端口、Spring Boot 默认 8080）检测回环端口是否已被监听；命中则返回 `port_in_use`（exit 2，含 `port`、`occupant {pid,name}`、`nextAction`），不自动杀占用进程。
3. `ctx.build(true)`：Maven 执行 `compile` + `dependency:build-classpath`（单模块直接目标；多模块用根 pom `-pl <module> -am`，递归解析 `<modules>` 并合并所有 reactor 模块的 `target/classes`）；Gradle 通过 init script 输出 runtimeClasspath 并构建 `classes`（支持单项目、多项目与嵌套子项目路径任务）；完整输出写入 `state/build.log`，返回片段截断约 1500 字符。编译失败返回 `compile_error`（exit 3，含 `buildLog`），不触碰 publish。
4. 解析层级候选，逐层启动：
   - **全量 publish 同步**：把构建产物根（Maven 本模块及递归 reactor 模块 `target/classes`；Gradle 递归子项目 `build/classes` + `build/resources`；`extraClasspath` 中存在的目录）复制到 `publish/`，先清空再复制，模块自身优先。
   - 构造 JVM 命令：L1 用 JBR java + HSA 参数；L2 写 `agent-config.properties`（随机 token、root=publish、`structural=reject`）并加 `-javaagent:<liven.jar>=config=...`；L3 用标准 java。Windows 且参数超 30000 字符、Java 9+ 时写 `launch-args.txt` 并以 `@argfile` 传参。
   - 重定向 stdout/stderr 到状态目录日志，工作目录为模块根；追加 `springProfiles` 与 `--server.port=<port>`。
   - **就绪等待**：Spring 应用匹配 `Started ... in ... seconds` / `Tomcat started on port` / `Netty started on port`（或自定义 `readyPattern`）；从日志解析端口与 context path；非 Spring 进程按端口或进程存活判断；每 5 秒向 stderr 输出进度并刷新 `progress.json`（`waiting_ready`，含 elapsed 与最后一行日志）。若仅 IPv6 回环可达且 IPv4 不可达，`baseUrl` 主机写 `localhost`。
   - **L1 校验**：确认 HSA 启动标记存在；touch publish 中主类 `.class` 文件作为 canary，最多 8s 等待 `Reloading classes [<mainClass>] (autoHotswap)`，同时检查 `Fail to reload classes`。
   - **L2 校验**：最多 5s 等待 agent handshake 文件并完成 `STATUS` 握手。
   - 成功写 `session.json`（layer、pid、稳定后的 pidStart、port、contextPath、baseUrl、mainClass、publishDir、bootVersion、dirty、canary、warnings 等）。pidStart 在 waitReady/canary 之后读取，避免刚启动时启动时间不稳定造成后续判活失败。
5. 失败清理子进程树并写入 `progress.json`（`failed`，phase 为具体错误如 `compile_error`/`port_in_use`），返回 `start_failed`（exit 3）与截断日志尾部；auto 模式继续尝试下一候选层。

### 应用变更（apply）

1. 锁；加载会话；校验进程存活（`pid` + 启动时间/启动 ticks 双校验，防 PID 复用）。
2. `dirty` 会话默认直接返回 `restart_required`（category=`dirty_session`，exit 4）；`--auto-restart` 立即重启并返回 `applied`（confirmation=`restart_performed`）；`--force` 跳过保护。
3. 增量构建；失败返回 `compile_error`（exit 3），publish 不变。
4. 对比新产物根与 publish：
   - 无差异 → `no_changes`。
   - 统计 added/modified/deleted 与 changedClasses；删除、资源文件变更直接归类 `restart_required`。
   - **L1 预检**（同步前读取 publish 旧字节）：阻断类名/父类/接口变更（`hierarchy_change`）、类修饰符变更（`structural_change`）、`<clinit>` 新增/删除/变化（`static_initializer_change`）。
   - **L2 预检**（同步前读取 publish 旧字节）：新增类阻断；对修改类逐字节解析 `ClassFile`，忽略方法体 Code，比较类/字段/方法签名、修饰符、注解、ConstantValue、`<clinit>`；任何差异判定不兼容并归类。
   - 无论是否可热替换，都把新字节增量同步进 publish（保证后续 restart 一定加载新产物）。
5. 执行：
   - L1：记录 HSA 日志偏移 → 同步 → 轮询新日志，收集 `Reloading classes [...] (autoHotswap)`、`add new spring bean '...'`、`Fail to reload classes [...] ... msg is ...`；出现证据后静默等待 `springReloadDelayMs + 300ms` 再确认；若有错误 → `restart_required`（`hierarchy_change` 或 `unsupported_structural_change`）；否则 `triggered`（confirmations 说明证据类型；无证据时附 notes 提示类可能尚未加载）。不把触发日志当成功，`verified=false`，nextAction=`verify_behavior`。
   - L2：通过预检的修改类调用 `APPLY 0 <fqcn>`：全部 `OK` → `applied`（confirmation=`redefineClasses_ok`）；混合结果 → `partial`；全部 `NOT_LOADED` → `triggered`（新字节已在 publish，首次加载生效）；`REJECTED` → `rejected`；`RESTART_REQUIRED`/解析错误 → `restart_required`；部分成功/失败都会标 dirty。
   - L3：`restart_required`（category=`layer_restart_only`）。
6. 若结果需要重启且开启 `--auto-restart`/`autoRestartOnUnsupported`，自动 `restart` 并把结果转为 `applied`（保留 `originalStatus`/`originalCategory`）。更新 `lastApply` 与 `dirty`。
7. **`--verify` 合并验证**：所有成功出口（`no_changes`、dirty `--auto-restart`、普通成功/自动重启成功）在返回前执行 `runVerify`。通过则附加 `verified:true` 与 `verification`；失败则保留 `applyStatus`，设置 `status=verify_failed`、`ok=false`、`exitCode=3`。热替换本身失败（exit 4 等）时不执行验证。

### 重启 / 停止 / 状态 / 日志 / 验证

- `restart`：停止旧进程 → 默认复用 publish 与 `cp.txt`（若主类或 classpath 缺失则退回编译+全量同步）→ 按会话层级重新启动；`--build` 先编译；`--layer` 可换层。
- `stop`：取消启动中的 worker（如有）→ 优雅终止（Windows `taskkill /T` 或 POSIX `SIGTERM`；Linux 递归扫描 `/proc/*/stat` ppid 收集后代整树终止）→ 3s 未退则强杀 → 等端口关闭 → 删除会话文件；无会话时清理残留 `progress.json`。
- `status`：进程存活（pid+启动时间）；不存在的会话返回 `not_started`，进程已死标记 `stale`；启动中返回 `starting`（phase/detail/elapsedMs/workerPid）；启动失败返回 `start_failed`（含 phase/detail）。`--wait` 轮询启动中状态。
- `logs`：按 `--lines` 输出尾部；`--agent` 优先 HSA 日志；`--err` 输出 stderr；`--stream` 增量跟随（pidStart 校验 + 连续 3 次进程消失才退出）。
- `verify`：进程、端口、层健康（L1 启动标记 / L2 agent STATUS）、`healthUrl`（或 `--health-url`）、HTTP 断言（`verifyUrl`/`--url` + `verifyExpect`/`--expect`，响应体包含断言文本）、自定义 `verifyCommand`（cwd=模块目录，环境变量 `LIVEN_BASE_URL`/`LIVEN_PORT`/`LIVEN_PID`/`LIVEN_LAYER`/`LIVEN_SESSION_FILE`/`LIVEN_APP_LOG`/`LIVEN_MODULE_DIR`，超时 `verifyTimeoutSec`，退出码 0 视为通过）；无行为检查配置时返回 `no_behavior_check_configured` 警告；任何失败 exit 3。

### watch

- 前提：存在存活会话，否则 `not_running`（exit 3）。
- 监听根：启动模块与同 reactor 模块的 `src/main/{java,kotlin,resources,groovy}`、配置 `watchPaths`、存在的 `extraClasspath` 目录；忽略 `target/`、`build/`、`.git/`、`.idea/`、`node_modules/`、`out/`、`bin/`。
- 快照使用 `路径 -> 长度:修改时间`；检测到变化后等待 `watchDebounceMs`（或 `--debounce`）直到连续扫描稳定，再调用与 CLI 相同的 `apply` 路径（透传 `--verify`/`--auto-restart`/`--force`/`--url`/`--expect`）。
- 输出 NDJSON 事件：`watch_started`、`change`、`apply_result`、`watch_stopped`；编译失败不退出，继续下一轮；`--once` 首次 apply 后退出，`--max-applies N` 限制次数；会话停止后退出。

### 配置分层

- 加载顺序（低 → 高）：全局 `$LIVEN_HOME/config.json` → 项目根 `.liven.json`（不存在时兼容旧 `.hotdev.json`）→ 模块 `.liven.json` → 项目根 `.liven.local.json` → 模块 `.liven.local.json` → CLI 覆盖。
- 合并规则：标量后者覆盖；数组追加去重；对象/`env` 递归合并；先由全局+根项目配置确定 `module`，再加载模块层配置；每层记录到 `configFiles`，`liven config` 显示来源与生效值。
- 新增配置：`verifyCommand`（字符串或数组）、`verifyUrl`、`verifyExpect`、`verifyTimeoutSec`（默认 30）、`watchPaths`、`watchIntervalMs`（默认 600）、`watchDebounceMs`（默认 500）。
- 构建工具发现：优先配置/项目 wrapper（`mvnw(.cmd)`、`gradlew(.bat)`；POSIX 无执行位时用 `/bin/sh` 调用）→ `MAVEN_HOME`/`PATH`；Maven 工作目录为模块目录，因此自动读取 `.mvn/maven.config` 并继承 `MAVEN_OPTS`/`MAVEN_ARGS`。
- `init` 生成最小 `.liven.json`（检测 module/mainClass），不覆盖已有配置（`--force` 覆盖），检测到 legacy 配置时提示；`config` 只读展示配置分层结果。

### 初始化与退出码

- `setup`：自动发现本机 JBR（已登记指针、配置 `jbrHome`/`LIVEN_JBR_HOME`、`JAVA_HOME`、`PATH` 中 java、JetBrains 常见安装目录等），验证 `isJbr` + enhanced redefinition + major≥17 后写入 `~/.liven/tools/jbr/<major>/path.txt`；HSA 2.0.5 缺失时从 Maven Central 下载到临时文件、校验固定 SHA-256 后原子移动到 `~/.liven/tools/hsa/2.0.5/hotswap-agent.jar`；把 HSA 同步到已登记 JBR 的 `lib/hotswap/` 槽位；支持 `--jbr-home`/`--hsa-jar` 手动注册、`--offline`（不联网）、`--force`（强制重下/覆盖）。幂等，输出 actions/tools/warnings。
- 退出码：0 成功、2 用法/配置/不支持/已在运行或启动中/端口占用、3 编译/启动/验证/会话不在运行、4 需重启/部分成功/被拒绝、5 锁/状态/agent 通信错误。

### 输出模型

- 命令默认输出单行 JSON；`--verbose` 输出完整字段。
- 默认瘦身：删除空数组字段（`warnings`/`layerWarnings`/`fallbacks`/`notes` 等），doctor 去掉各层 `capabilities` 并精简 combo；start/up/restart 的 combo 仅保留 `os/buildTool/projectJdkVersion/projectJdkMajor/jbrMajor/jbrVersion/hsaVersion/springBootVersion/module/mainClass`。
- 进度与诊断写 stderr（`[liven] <phase>: <detail>`）与 `progress.json`；worker 日志写 `worker.log`；构建全量日志写 `build.log`。

## publish 隔离

编译工具会直接写 `target/classes`；Maven compiler 在编译失败时会清空输出目录，运行中应用若直接挂载该目录会瞬间丢类。liven 把所有运行期 classpath 第一项固定为状态目录下的 `publish/`：

- 编译失败：`apply`/`start` 在同步前返回，publish 原样保留；
- 编译成功：按文件 SHA-256 增量复制/删除，未变化的类不触发文件事件；
- 多模块/嵌套：递归解析 Maven `<modules>`（深度上限 8）或扫描 Gradle 子项目构建输出，publish 合并本模块与同 reactor 模块（本模块路径优先）；classpath 中 publish 位于最前，覆盖后续的模块目录与依赖 jar；对公共模块源码的修改同样进入 publish 与 watch 范围；
- `extraClasspath` 中存在的目录也纳入 classpath、snapshot 与 watch，用于外部已编译模块的变更检测。

## L2 agent 协议与安全

- 入口：`premain`/`agentmain` 捕获所有异常，初始化失败仅打印 `[liven-agent] init failed (fail-open)`，绝不阻止应用启动。
- 配置：`config=<properties>`，包含 `token`、`handshake`、`root.N`（规范化目录）、`structural=reject|attempt`。
- 监听：通配随机端口（以兼容仅 IPv6 或双栈环境）；accept 后校验客户端地址必须是回环（含 IPv4-mapped IPv6），否则关闭连接；握手文件写到 CLI 指定的状态目录（原子写）。
- 文本协议（UTF-8 行）：
  - `TOKEN <token>` → `OK` / `ERR auth`
  - `PING` → `PONG`
  - `STATUS` → `OK roots=N structuralReject=...`
  - `APPLY <rootIdx> <fqcn>`：
    - 校验类名格式与目标路径在 root 内；
    - 读取 root 中最新 class 字节（即 publish 中已同步的新字节），用 `ClassFile` 解析；
    - 用系统类加载器 `Class.forName(fqcn, false, ...)`：未加载 → `NOT_LOADED`；bootstrap 类 → `ERR bootstrap_class`；已加载类的 CodeSource 不在 root 下 → `LOADER_MISMATCH`（防止重定义依赖中的同名类）；
    - 反射对比父类、接口、非合成字段/方法签名与 `ClassFile` 元数据；
    - `structural=reject` 且结构不同 → `RESTART_REQUIRED <fqcn> <diff>`；
    - 调用 `Instrumentation.redefineClasses` → `OK <fqcn>` 或 `REJECTED <fqcn> <root cause>: <msg>`。
  - `QUIT` → `BYE`
- CLI 启动 L2 时每次生成 32 位随机 hex token 写入权限受限的状态目录文件，不放入 JVM 命令行参数。客户端连接依次尝试 `127.0.0.1`、`::1`。

## 实际验证记录

### 2026-12-23 V1.0 内核（Windows）

在 `phase0/fixtures/` 上实测：

- L1（JBR21）：Boot 2.7.18（含 release 8 夹具）、3.5.0、4.0.1 启动 canary 约 293–427ms；方法体 apply 返回 `triggered` 且接口立即返回新值；新增 `@RestController` 约 3.8s 观察到 `add new spring bean` 后生效；父类变更由预检/日志判定 `restart_required`；`<clinit>` 变更预检阻断；删除源文件判定 `delete_or_rename` 且运行中旧路由仍可用；资源变更判定 `resource_change`；dirty 保护与 `--auto-restart` 正常。
- L1（JBR17/25）：Boot 3.5.0 启动与 canary 正常。
- L2：标准 JDK 8（Boot 2.7.18）、JDK 17/21（Boot 3.5.0）方法体 `applied`；结构变更预检 `restart_required` 且重启后新字段可见；JDK 8 上 `--auto-restart` 完成重启并加载新字段；agent 通信、fail-open 与重启流程正常。
- L3：显式 L3 启动、`apply` 返回 `restart_required(layer_restart_only)`、`restart` 后新值生效。
- 多模块 Maven（`common` + `app`）：L1（`--allow-experimental`）与 L2 修改应用模块和公共模块的方法体均可热替换生效。
- 真实多模块项目（Boot 3.2.12，根聚合 + 应用模块 + 依赖模块，JDK21/JBR21）：L1 启动 ready≈67–68s、canary 245–358ms；新增 `@RestController` / 修改方法体后 `apply` 返回 `triggered`，接口返回新值；L2 `agent_status_ok` 且方法体 `applied`；L3 启动 ready≈47–54s，`apply` 返回 `restart_required(layer_restart_only)`，`restart` 后生效。默认启动自动选 L1 且 `supportLevel=tested`。期间修复 Windows 命令行超 30000 字符时用 `@argfile` 传参；验证后清理临时探针，未改动企业仓跟踪文件。
- CLI 自身 bytecode 为 Java 8；在 JDK 8 上运行 `version` 与 `doctor` 正常。

### 2026-12-23 V1.1 P0/P1（Windows + Linux/WSL）

新增跨平台测试夹具（纯 Java `com.sun.net.httpserver`，无 Spring 依赖）与 `tests/smoke.sh`：

- `tests/fixtures/plain-http`（Maven 单模块、标准 JDK）
- `tests/fixtures/maven-nested`（根 → `platform` → `core` + `app` 嵌套聚合，module=`platform/app`）
- `tests/fixtures/gradle-plain`（Gradle 单项目）
- `tests/fixtures/gradle-multi`（Gradle 多项目 `app` + `core`，module=`app`）

Windows（Git Bash，JDK 21 构建，Gradle 8.10.2）与 WSL Ubuntu（JDK 21、Maven 3.9.6、Gradle 8.10.2）运行 `bash tests/smoke.sh` 全部通过，覆盖：

- `version`；配置分层（全局 + 项目根 + 模块 + `.liven.local.json` + CLI 合并与数组追加去重、`config` 输出）；
- 隔离 `LIVEN_HOME` 下 detached `up` + `status --wait`、二次 `up` 复用 `reused:true` 同 pid、`apply --verify` 成功后接口返回新值（L2 `applied`/`redefineClasses_ok`）；
- 编译错误 exit 3、publish 不被改动、`verifyCommand` 可用；
- 端口占用返回 `port_in_use`（exit 2 + occupant），`status` 为 `start_failed`/`port_in_use`，`stop` 后回到 `not_started`；
- `watch --once` 与 debounce 自动 apply + 验证通过；
- L3 `apply` 返回 `restart_required(layer_restart_only)` → `restart` → `verify` 通过；
- 嵌套 Maven 修改公共模块 `core` 后 `changedClasses` 含 `example.Core` 并热替换；
- Gradle 单项目与多项目构建/classpath/公共模块热替换。
- 其他手工验证：`up --detach` + `state/starting` 复用与 `stop` 取消；`setup` 隔离 home 首次下载 HSA（SHA-256 校验通过），二次运行 `up_to_date`；离线模式 `--offline`/`--offline --force` 不联网；`.mvn/maven.config` 原生发现；`init` 生成配置与 `--force` 覆盖；L2 agent 在仅 IPv6 回环可达环境中通过 `localhost` 正常通信；Linux `/proc/<pid>/stat` 启动 ticks 标识在 detached worker、stop、reuse 场景稳定。
- 环境特定现象（不改变产品行为）：部分 Linux/WSL 环境回环栈异常导致 Gradle 8.10.2 守护进程连接失败，需在调用环境中设置 `JAVA_TOOL_OPTIONS=-Djava.net.preferIPv6Addresses=true`（或 `-Djava.net.preferIPv4Stack=true`）；测试夹具监听通配地址以同时兼容 IPv4/IPv6。

### CI 与尚未本地验证项

- `.github/workflows/ci.yml`：Windows / Ubuntu / macOS，JDK 21，Gradle 8.10.2，执行 `bash cli/build.sh` 与 `bash tests/smoke.sh`。
- `.github/workflows/release.yml`：推送 `v*` 标签时在 Linux 构建并附带 `liven.jar` 与 `liven-skill-<tag>.zip` 创建 GitHub Release。
- 尚未本地实测：macOS 运行路径（代码按 POSIX 路径实现并有 CI 覆盖）；Linux 上的 L1（仅 Windows 实测）；Gradle 项目 L1；嵌套多模块 L1；真实大型 Spring 项目的全部代理/事务场景。
