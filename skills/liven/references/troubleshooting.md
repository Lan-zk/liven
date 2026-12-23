# 故障排查

## 启动阶段

| 现象 / status | 原因 | 处理 |
|---|---|---|
| `unsupported_layer`（exit 2） | 显式指定层不可用，`blockers` 列出原因 | 看 `layers` 的 `blockers/warnings`：缺 JBR/HSA 先 `liven setup`；或改用 `--layer L2/L3`；或未验证组合加 `--allow-experimental` |
| `compile_error`（exit 3） | 构建失败；publish 未被改动 | 看 `buildOutput`/`buildCommand`；Maven 可透传 `--maven-arg`（如自定义 settings、repo）；修好后重跑 `start`/`apply` |
| `Fatal error compiling: 无效的标记: --release` | JDK 8 运行 JDK 同时用于编译了带 `<release>8</release>` 的项目 | `--build-java-home <JDK9+>` 或配置 `buildJavaHome`；运行 JDK 仍用 `--java-home <JDK8>` |
| `no_main_class`（exit 2） | 未从源码/编译产物识别到主类 | 配置 `mainClass` 或 `--main-class`；检查源码是否在标准目录 |
| `start_timeout` | 超过 `startTimeoutSec` 未出现就绪标志 | 看 `logTail`/`liven logs`；自定义启动日志用 `readyPattern`；启动慢加大 `startTimeoutSec` |
| `process_exited_before_ready` | 应用启动即退出 | 看 `logTail`（端口占用、配置错误、缺少依赖）；`liven logs --err` |
| `port_not_open` | 就绪标志出现但端口未监听 | 检查日志端口解析、context/端口占用；必要时 `--port` 覆盖 |
| `canary_timeout` / `hsa_not_loaded` | L1 HSA 未加载或不响应 touch | 确认 JBR 启动参数 `-XX:+AllowEnhancedClassRedefinition -XX:HotswapAgent=fatjar`、HSA jar 位于 `<JBR>/lib/hotswap/hotswap-agent.jar`、`hsaVersion=2.0.5`；auto 模式会自动回退 L2/L3；也可以显式 `--layer L2` |
| `agent_not_ready` | L2 agent 握手失败（fail-open 初始化失败） | 看 `app.log` 中 `[liven-agent] init failed (fail-open)`；确认 `liven.jar` 存在（`LIVEN_JAR` 可覆盖路径）、`--java-home` ≥ JDK8；必要时回退 L3 |
| `already_running`（exit 2） | 已有存活会话 | 用 `liven status` 查看；增量用 `apply`，需要重启用 `restart`，结束用 `stop` |
| `port already in use` | 旧进程未退出或端口被其他程序占用 | `liven stop` 后再 `start`；`liven status` 查 stale 会话；检查端口占用 |

## apply 阶段

| 现象 / status | 原因 | 处理 |
|---|---|---|
| `no_changes` | 编译产物与 publish 哈希一致 | 确认源码已保存并实际参与编译；若改了资源文件/删除文件但目标未变，检查构建是否清理 stale 输出 |
| `triggered` 但接口仍旧值 | L1 触发证据出现但 Spring 刷新未完成/类未加载/Bean 依赖未重建 | 等待约 1–3 秒后重查；`liven logs --agent` 看 `SpringBeanReload` / `Fail to reload`；用 `verify --url --expect` 判定；仍失败则 `restart` |
| `triggered` 且 `notes` 说无证据 | 修改的类尚未被类加载器加载，HSA 无需 Reload | 新字节已在 publish；首次访问触发加载即生效，验证行为 |
| `restart_required` + `hierarchy_change` | 改了父类/接口 | 运行 `liven restart`；确认新父类/接口实现无编译问题 |
| `restart_required` + `structural_change`（L2） | L2 只支持方法体；新增/删除字段、方法、类、修饰符、常量等 | `liven restart`，或 `apply --auto-restart` |
| `restart_required` + `static_initializer_change` | 改了 `<clinit>`（如新增静态初始化/字段初始化表达式） | `liven restart` |
| `restart_required` + `annotation_change`（L2） | 注解变更（含 Spring 注解） | L1 可尝试（部分支持）；L2 需 `restart` |
| `restart_required` + `delete_or_rename` / `resource_change` | 删除类或资源文件变动 | `restart`（HSA/L2 不处理删除/资源） |
| `restart_required` + `dirty_session` | 会话上次 apply 未完整成功 | `liven restart`；或 `apply --force`；或 `apply --auto-restart` |
| `partial` / `rejected` | L2 agent/JVM 拒绝部分或全部类 | `liven restart`；看 `details[].detail` 定位原因（`REJECTED ...`） |
| `session_error`（exit 5） | L2 agent socket 不可达/握手失效 | `liven status` 看 `agentStatus`；`restart`；若仍失败检查残留进程 |
| 编译失败后服务行为异常 | 不会发生 publish 污染（编译失败直接返回） | 如已出现异常，检查是否曾手工挂载 `target/classes` 或手工改 publish；`liven restart` 重新全量同步 |

## 运行与诊断

- `liven status`：`stale=true` 表示会话文件存在但进程已退出（`start` 会自动清理旧会话）；`dirty=true` 需重启或强制。
- `liven logs --lines 200`：默认 `app.log`；`--err` 看 stderr；`--agent` 看 `hotswap-agent.log`（L1）；`--stream` 持续跟随。
- L1 日志关键行：`Loading Hotswap agent 2.0.5`、`Starting HotswapAgent`、`Reloading classes [...] (autoHotswap)`、`Fail to reload classes [...] ... msg is ...`、`add new spring bean '...'`、`SpringBeanReload ...`。
- L2 日志关键行：`[liven-agent] listening on 127.0.0.1:<port> roots=N structuralReject=true`、`[liven-agent] init failed (fail-open): ...`。
- 进程与端口：`liven stop` 会先尝试优雅终止再强杀子进程树，并等待端口关闭。
- 锁冲突（exit 5）：同一项目有并发 `start/apply/restart/stop`；等待对方完成，确认没有僵死 liven/mvn 进程。不要手工删除 `lock` 文件来绕过（文件锁随进程释放）。

## 多模块 / Gradle

- 多模块必须在项目根配置 `module`（或 `--module`），否则会按根目录无构建工具处理。构建失败/主类找不到时先确认 `liven doctor` 的 `combo.module`、`combo.mainClass`、`springBootVersion`（已支持读取根 pom 的 Boot BOM/parent 版本）。
- 多模块 L1 在 Windows + Maven 单层聚合 + JBR21 下已纳入 tested，直接 `liven start` 自动选 L1；非 JBR21 多模块或 Gradle 仍为 experimental，需 `--allow-experimental`。修改公共模块源码同样会进入 publish 并触发重载。
- Gradle：确认 `build.gradle(.kts)`、`gradlew`/`gradle` 可用；当前标记 experimental，遇到 init script 或 classpath 输出问题可退回显式 `--layer L3` 或使用 Maven。
- 运行结束后 `liven stop`；残留 `publish/` 与日志可保留用于排查，CLI 下次会全量覆盖 publish。
