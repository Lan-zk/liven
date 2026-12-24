# 故障排查

## 启动阶段

| 现象 / status | 原因 | 处理 |
|---|---|---|
| `unsupported_layer`（exit 2） | 显式指定层不可用，`blockers` 列出原因 | 看 `layers` 的 `blockers/warnings`：缺 JBR/HSA 先 `liven setup`；或改用 `--layer L2/L3`；或未验证组合加 `--allow-experimental` |
| `port_in_use`（exit 2） | 目标端口已被监听；返回 `occupant{pid,name}` 与 `nextAction` | CLI 不会自动杀进程：向用户确认后停止占用进程，或用 `--port <other>` 换端口；若占用者是旧 liven 会话先 `liven stop` |
| `compile_error`（exit 3） | 构建失败；publish 未被改动 | 读 `buildOutput` 与 `buildLog` 路径（完整日志在状态目录 `build.log`）；Maven 可透传 `--maven-arg`（settings、repo）或写入 `.mvn/maven.config`；修复后重试 |
| `Fatal error compiling: 无效的标记: --release` | JDK 8 运行 JDK 同时用于编译了带 `<release>8</release>` 的项目 | `--build-java-home <JDK9+>` 或配置 `buildJavaHome`；运行 JDK 仍用 `--java-home <JDK8>` |
| `no_main_class`（exit 2） | 未从源码/编译产物识别到主类 | 配置 `mainClass` 或 `--main-class`；检查源码是否在标准目录 |
| `start_timeout` | 超过 `startTimeoutSec` 未出现就绪标志 | `status --wait` / `progress.json` 看 `phase`/`elapsedMs`；`liven logs` 看尾部日志；自定义启动日志用 `readyPattern`；启动慢加大 `startTimeoutSec` 或改用 `up --detach` + `status --wait` |
| `process_exited_before_ready` | 应用启动即退出 | 看 `logTail`/`liven logs --err`（端口占用、配置错误、缺少依赖） |
| `port_not_open` | 就绪标志出现但端口未监听 | 检查日志端口解析、context/端口占用；必要时 `--port` 覆盖 |
| `canary_timeout` / `hsa_not_loaded` | L1 HSA 未加载或不响应 touch | 确认 JBR 启动参数 `-XX:+AllowEnhancedClassRedefinition -XX:HotswapAgent=fatjar`、HSA jar 位于 `<JBR>/lib/hotswap/hotswap-agent.jar`、`hsaVersion=2.0.5`、`liven setup` 已准备；auto 模式会自动回退 L2/L3；也可显式 `--layer L2` |
| `agent_not_ready` | L2 agent 握手失败（fail-open 初始化失败） | 看 `app.log` 中 `[liven-agent] init failed (fail-open)`；确认 `liven.jar` 存在（`LIVEN_JAR` 可覆盖路径）、`--java-home` ≥ JDK8；必要时回退 L3 |
| `already_running`（exit 2） | 已有存活会话 | 用 `liven status` 查看；日常改用幂等 `liven up`；增量用 `apply`，重启用 `restart`，结束用 `stop` |
| `already_starting`（exit 2） | 已有 detached worker 正在启动 | 用 `liven status --wait --timeout N` 等待，或 `liven stop` 取消后重新启动 |
| `status=starting` 长时间不结束 | 后台启动 worker 仍在构建/等待就绪 | `status` 输出 `phase`/`detail`/`elapsedMs`/`workerPid` 与 `workerLog`；看 `worker.log`、`build.log`、`app.log`；必要时 `liven stop` 取消（会终止 worker 与应用进程） |
| `start_failed` 且 `phase=port_in_use` | 后台/detached 启动的端口冲突 | 按 `port`/`occupant` 处理后重新 `liven up`；`liven stop` 可清理残留 progress |
| 启动过程“无响应” | 同步启动正在构建或等待就绪 | stderr 每 5 秒输出 `[liven] waiting_ready: ...`；长任务改用 `up --detach` + `status --wait`；构建日志在 `build.log` |

## apply / verify 阶段

| 现象 / status | 原因 | 处理 |
|---|---|---|
| `no_changes` | 编译产物与 publish 哈希一致 | 确认源码已保存并实际参与编译；若改了资源文件/删除文件但目标未变，检查构建是否清理 stale 输出 |
| `triggered` 但接口仍旧值 | L1 触发证据出现但 Spring 刷新未完成/类未加载/Bean 依赖未重建 | 等待约 1–3 秒后重查；`liven logs --agent` 看 `SpringBeanReload` / `Fail to reload`；使用 `apply --verify`/`verify --url --expect` 判定；仍失败则 `restart` |
| `triggered` 且 `notes` 说无证据 | 修改的类尚未被类加载器加载，HSA 无需 Reload | 新字节已在 publish；首次访问触发加载即生效，验证行为 |
| `restart_required` + `hierarchy_change` | 改了父类/接口 | 运行 `liven restart`；确认新父类/接口实现无编译问题 |
| `restart_required` + `structural_change`（L2） | L2 只支持方法体；新增/删除字段、方法、类、修饰符、常量等 | `liven restart`，或 `apply --auto-restart` |
| `restart_required` + `static_initializer_change` | 改了 `<clinit>`（如新增静态初始化/字段初始化表达式） | `liven restart` |
| `restart_required` + `delete_or_rename` / `resource_change` | 删除类或资源文件变动 | `restart`（HSA/L2 不处理删除/资源） |
| `restart_required` + `dirty_session` | 会话上次 apply 未完整成功 | `liven restart`；或 `apply --force`；或 `apply --auto-restart` |
| `restart_required` + `layer_restart_only` | 会话层为 L3 | `liven restart`（或 `apply --auto-restart`） |
| `partial` / `rejected` | L2 agent/JVM 拒绝部分或全部类 | `liven restart`；看 `details[].detail` 定位原因（`REJECTED ...`） |
| `session_error`（exit 5） | L2 agent socket 不可达/握手失效 | `liven status` 看 `agentStatus`；`restart`；若仍失败检查残留进程 |
| `verify_failed`（exit 3，`applyStatus` 保留） | 热替换已执行但行为验证失败 | 看 `verification.checks`（`process`/`port`/`agent`/`health`/`http`/`command` 哪项失败）与 `detail`；读 `liven logs`；修复后重新 `apply --verify` 或 `verify`；必要 `restart` |
| `no_behavior_check_configured` 警告 | 只做了基础检查，未配置 `verifyUrl`/`verifyExpect`/`verifyCommand` | 在 `.liven.json` 配置行为断言或传 `--url --expect`/`--verify-command` |
| 编译失败后服务行为异常 | 不应发生 publish 污染（编译失败直接返回且 `publishUntouched:true`） | 如已出现异常，检查是否曾手工挂载 `target/classes` 或手工改 publish；`liven restart` 重新全量同步 |

## watch

| 现象 | 原因 | 处理 |
|---|---|---|
| `not_running`（exit 3） | watch 需要已启动会话 | 先 `liven up`，再 `liven watch` |
| watch 不触发 | 修改文件不在监听目录（如外部依赖模块未配 `extraClasspath`/`watchPaths`）或刚改就检查 | 配置 `watchPaths`/`extraClasspath`；确认 `--once`/`--interval`/`--debounce`；看 `watch_started` 事件里的 roots（或 `--verbose`） |
| watch 输出与日志混杂 | stdout 是 NDJSON 事件流 | 用 `--verbose` 或重定向处理；事件类型 `watch_started`/`change`/`apply_result`/`watch_stopped` |

## 运行与诊断

- `liven status`：`stale=true` 表示会话文件存在但进程已退出（`start`/`up` 会自动清理旧会话）；`dirty=true` 需重启或强制；`starting` 时看 `phase`/`elapsedMs`/`workerPid`/`workerLog`。
- `liven logs --lines 200`：默认 `app.log`；`--err` 看 stderr；`--agent` 看 `hotswap-agent.log`（L1）；`--stream` 持续跟随。
- L1 日志关键行：`Loading Hotswap agent 2.0.5`、`Starting HotswapAgent`、`Reloading classes [...] (autoHotswap)`、`Fail to reload classes [...] ... msg is ...`、`add new spring bean '...'`、`SpringBeanReload ...`。
- L2 日志关键行：`[liven-agent] listening on loopback port=<port> roots=N structuralReject=true`、`[liven-agent] init failed (fail-open): ...`。
- 状态文件：`progress.json` 记录启动进度/失败原因；`build.log` 是完整构建输出；`worker.log` 是 detached worker 输出；`publish/` 是运行期发布目录。
- 进程与端口：POSIX 下 `liven stop` 会递归收集子进程后先 TERM 再 KILL（Linux 还会用 `/proc` 清理 worker 的应用进程）；Windows 使用 `taskkill /T`；并等待端口关闭。
- 锁冲突（exit 5）：同一项目有并发 `start/up/apply/restart/stop`；等待对方完成，确认没有僵死 liven/mvn 进程。不要手工删除 `lock` 文件来绕过（文件锁随进程释放）。

## 多模块 / Gradle / 跨平台

- 多模块必须在项目根配置 `module`（或 `--module`），否则会按根目录无构建工具处理。构建失败/主类找不到时先确认 `liven doctor` 的 `combo.module`、`combo.mainClass`、`springBootVersion`（已支持读取根 pom 的 Boot BOM/parent 版本）。
- 多模块 Maven 支持递归 `<modules>`（如根→`platform`→`core`+`app`），`module` 可写嵌套路径；公共模块源码变更会进入 publish 与 watch 范围。
- 多模块 L1 在 Windows + Maven 单层聚合 + JBR21 下纳入 tested，直接 `liven up` 自动选 L1；嵌套多模块、非 JBR21 多模块、Gradle 项目 L1 为 experimental，需 `--allow-experimental`。
- Gradle：L2/L3 已纳入 tested（Windows/Linux，Gradle 8.10.2 单/多项目）；确认 `gradlew`/`gradle` 可用、`liven doctor --verbose` 中 `buildTool=gradle`、`classpathEntries` 正常；若 init script 或 classpath 输出异常可显式 `--layer L3`。部分 Linux/WSL 回环栈异常环境运行 Gradle 守护进程需设置 `JAVA_TOOL_OPTIONS=-Djava.net.preferIPv6Addresses=true`（或 `-Djava.net.preferIPv4Stack=true`）。
- 仅 IPv6 回环可达环境：liven 的端口检查、HTTP 验证与 L2 agent 客户端同时尝试 IPv4/IPv6，会在需要时用 `localhost` 作为 baseUrl；若自定义验证访问 `127.0.0.1` 不通，改访问 `localhost` 或 `[::1]`。
- Windows 长 classpath（命令行超 30000 字符）：CLI 在 Java 9+ 自动写 `launch-args.txt` 并用 `@argfile` 启动，无需手工处理。
- 运行结束后 `liven stop`；残留 `publish/` 与日志可保留用于排查，CLI 下次会全量覆盖 publish。
