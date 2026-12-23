# V1.0 设计

## 目标与边界

面向“agent 在对话中启动并迭代本地 Java/Spring Boot 项目”的工作流：

- agent 能通过统一 CLI 启动项目（自动探测构建工具、主类、端口、JDK/JBR/Boot 组合）；
- 启动后的方法体等小改动通过 `apply` 热替换，不重启服务；
- 明确区分“已热替换（L2 applied）”“已触发需行为验证（L1 triggered）”“必须重启（restart_required）”“编译失败（compile_error）”；
- 无商业授权依赖，只使用开源组件与自研代码；跨 JDK/Boot 版本通过分层兼容。

非目标：远程部署、容器/集群、生产热更新、IDE 插件。

## 分层

| 层 | 组件 | 说明 |
|---|---|---|
| L1 | JBR 17/21/25 + HotSwapAgent 2.0.5 | `-XX:+AllowEnhancedClassRedefinition -XX:HotswapAgent=fatjar -DautoHotswap=true -DLOGFILE=<hsaLog>`；结构增删交付给 JBR，Spring 元数据刷新交付给 HSA 插件 |
| L2 | 自研 Java agent（hotdev.jar 同时是 CLI 与 `-javaagent`） | Java 8 字节码，零第三方依赖；无 JBR 也可用；只允许方法体变更 |
| L3 | 停止 + 重启 | 任意变更兜底；默认不自动重启 |

选择顺序：显式 `layer` 必须可用且不走回退；`auto` 按推荐层级（L1 → L2 → L3，L1 experimental 需 `allowExperimental`）尝试，运行期失败（如 canary 超时、agent 未就绪）继续尝试后续可用层，并在结果 `fallbacks` 中记录原因。

### 兼容性门槛

- `doctor` 输出 `combo`（OS、构建工具、主类、JDK/JBR/HSA 版本、Boot 版本、模块）与每层 `available/supportLevel/blockers/warnings/capabilities`。
- L1 阻塞：无构建工具/主类、JBR 缺失/非 JBR/不支持 enhanced redefinition/JBR<17、HSA 缺失、Boot 1.x、Boot 2.x + JBR 25。
- L1 `tested` 组合：JBR21 + Boot 2.7/3.2/3.5/4.0，JBR17/25 + Boot 3.5（Windows）；多模块 Maven 仅在 JBR21 下纳入 `tested`，其余无阻塞组合为 `experimental`，需要 `allowExperimental`。
- L2 阻塞：无构建工具/主类、JDK<8；L3 阻塞同上。Windows + Maven（含单层多模块聚合）的 L2/L3 为 `tested`。
- 多模块 Maven（单层聚合、Windows、JBR21）与 Gradle 区分：前者纳入 `tested`，Gradle 与非 JBR21 多模块 L1 仍为 `experimental`（Gradle 未实测）。

## 命令与状态机

### 启动（start）

1. 获取目录文件锁；若存在存活会话则拒绝（`already_running`，exit 2）。
2. `ctx.build(true)`：Maven 执行 `compile` + `dependency:build-classpath`（多模块用根 pom `-pl <module> -am`，classpath 输出到按 artifactId 命名的文件）；Gradle 执行 `classes` + init script 输出 runtimeClasspath；编译失败返回 `compile_error`（exit 3），不触碰 publish。
3. 解析层级候选，逐层启动：
   - **全量 publish 同步**：把构建产物根（Maven 本模块及兄弟模块 `target/classes`；Gradle `build/classes` + `build/resources`）复制到 `publish/`，先清空再复制，模块自身优先。
   - 构造 JVM 命令：L1 用 JBR java + HSA 参数；L2 写 `agent-config.properties`（随机 token、root=publish、`structural=reject`）并加 `-javaagent:<hotdev.jar>=config=...`；L3 用标准 java。
   - 重定向 stdout/stderr 到状态目录日志，工作目录为模块根；追加 `springProfiles` 与 `--server.port=<port>`（可配置端口时）。
   - **就绪等待**：Spring 应用匹配 `Started ... in ... seconds` / `Tomcat started on port` / `Netty started on port`（或自定义 `readyPattern`）；从日志解析端口与 context path；非 Spring 进程按端口或进程存活判断。
   - **L1 校验**：确认 HSA 启动标记存在；touch publish 中主类 `.class` 文件作为 canary，最多 8s 等待 `Reloading classes [<mainClass>] (autoHotswap)`，同时检查 `Fail to reload classes`。
   - **L2 校验**：最多 5s 等待 agent handshake 文件并完成 `STATUS` 握手。
   - 成功写 `session.json`（layer、pid、pidStart、port、contextPath、baseUrl、mainClass、publishDir、bootVersion、dirty、canary、warnings 等）。
4. 失败清理子进程树并返回 `start_failed`（exit 3）与日志尾部；auto 模式会继续下一候选层。

### 应用变更（apply）

1. 锁；加载会话；校验进程存活（`pid` + 启动时间双校验，防 PID 复用）。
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

### 重启 / 停止 / 状态 / 日志 / 验证

- `restart`：停止旧进程 → 默认复用 publish 与 `cp.txt`（若主类或 classpath 缺失则退回编译+全量同步）→ 按会话层级重新启动；`--build` 先编译；`--layer` 可换层。
- `stop`：优雅终止（`taskkill /T` 或 `SIGTERM`），3s 未退则强杀，等端口关闭，删除会话文件。
- `status`：进程存活（pid+启动时间），不存在的会话返回 `not_started`，进程已死标记 `stale`。
- `logs`：按 `--lines` 输出尾部；`--agent` 优先 HSA 日志；`--err` 输出 stderr；`--stream` 增量跟随。
- `verify`：进程、端口、层健康（L1 启动标记 / L2 agent STATUS）、配置的 `healthUrl`、可选 `--url`/`--expect`；任何失败 exit 3。

### 初始化与退出码

- `setup` 只写 `~/.hotdev/tools/`：JBR 用 `<major>/path.txt` 指针（避免复制大目录），HSA 固定版本目录并校验收据；可顺手把 HSA 放进 JBR 的 `lib/hotswap/hotswap-agent.jar`。
- 退出码：0 成功、2 用法/配置/不支持/已在运行、3 编译/启动/验证/会话不在运行、4 需重启/部分成功/被拒绝、5 锁/状态/agent 通信错误。

## publish 隔离

编译工具会直接写 `target/classes`；Maven compiler 在编译失败时会清空输出目录，运行中应用若直接挂载该目录会瞬间丢类。V1 把所有运行期 classpath 第一项固定为状态目录下的 `publish/`：

- 编译失败：`apply`/`start` 在同步前返回，publish 原样保留；
- 编译成功：按文件 SHA-256 增量复制/删除，未变化的类不触发文件事件；
- 多模块：publish 合并本模块与兄弟模块的 `target/classes`（本模块路径优先），classpath 中 publish 位于最前，覆盖后续的模块目录与依赖 jar；对公共模块源码的修改同样会进入 publish，因此 L1 HSA watcher 与 L2 agent 都能处理。

## L2 agent 协议与安全

- 入口：`premain`/`agentmain` 捕获所有异常，初始化失败仅打印 `[hotdev-agent] init failed (fail-open)`，绝不阻止应用启动。
- 配置：`config=<properties>`，包含 `token`、`handshake`、`root.N`（规范化目录）、`structural=reject|attempt`。
- 监听：`127.0.0.1` 随机端口；握手文件写到 CLI 指定的状态目录（原子写）。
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
- CLI 启动 L2 时每次生成 32 位随机 hex token 写入权限受限的状态目录文件，不放入 JVM 命令行参数；agent 只绑定回环地址。

## 实际验证记录（2026-12-23，Windows）

在 `phase0/fixtures/` 上使用重构后的 `hotdev.jar` 实测：

- L1（JBR21）：Boot 2.7.18（含 release 8 夹具）、3.5.0、4.0.1 启动 canary 约 293–427ms；方法体 apply 返回 `triggered` 且接口立即返回新值；新增 `@RestController` 约 3.8s 观察到 `add new spring bean` 后生效；父类变更由预检/日志判定 `restart_required`；`<clinit>` 变更预检阻断；删除源文件判定 `delete_or_rename` 且运行中旧路由仍可用；资源变更判定 `resource_change`；dirty 保护与 `--auto-restart` 正常。
- L1（JBR17/25）：Boot 3.5.0 启动与 canary 正常。
- L2：标准 JDK 8（Boot 2.7.18）、JDK 17/21（Boot 3.5.0）方法体 `applied`；结构变更预检 `restart_required` 且重启后新字段可见；JDK 8 上 `--auto-restart` 完成重启并加载新字段；agent 通信、fail-open 与重启流程正常。
- L3：显式 L3 启动、`apply` 返回 `restart_required(layer_restart_only)`、`restart` 后新值生效。
- 多模块 Maven（`common` + `app`）：L1（`--allow-experimental`）与 L2 修改应用模块和公共模块的方法体均可热替换生效。
- 真实多模块项目（Boot 3.2.12，根聚合 + 应用模块 + 依赖模块，JDK21/JBR21）：L1 启动 ready≈67–68s、canary 245–358ms；新增 `@RestController` 后 `apply` 返回 `triggered`，接口 200 返回新值；修改方法体后 `apply` 返回 `triggered`，同 PID 接口返回新值；L2 启动 `agent_status_ok`，方法体 `apply` 返回 `applied` 且接口返回新值；L3 启动 ready≈47–54s，`apply` 返回 `restart_required(layer_restart_only)`，`restart` 后新值生效。默认 `hotdev start`（不带 `--allow-experimental`）自动选择 L1 且 `supportLevel=tested`。期间修复 start 结果中 classpath 推导的 Boot 版本被 `detectStatic` 置空的问题，并在 Windows 命令行超过 30000 字符时改用 JDK 9+ `@argfile` 传参（长 classpath 场景实测通过）；验证后已清理临时探针，未改动企业仓跟踪文件。
- CLI 自身 bytecode 为 Java 8；在 JDK 8 上运行 `version` 与 `doctor` 正常。

未实测：Gradle 构建路径（本机无 Gradle）、非 Windows 平台、多级嵌套/上层聚合多模块、真实大型 Spring 项目的全部代理/事务场景。
