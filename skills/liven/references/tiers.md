# 层级与状态语义

## 三层能力对照

| 能力 | L1（JBR + HSA 2.0.5） | L2（自研 agent） | L3（重启） |
|---|---|---|---|
| 方法体修改 | 支持（HSA 触发，需行为验证） | 支持（`redefineClasses`，`applied`） | 重启后生效 |
| 新增类 / Spring 新 Bean / 控制器 | 支持（需 1.6s+ 刷新窗口；观察 `add new spring bean`） | 不支持（预检 `restart_required`） | 重启后生效 |
| 增删字段 / 方法 / 接口 | JBR enhanced redefinition 支持（部分组合需验证） | 不支持（预检/agent 结构比对拒绝） | 重启后生效 |
| 注解变更（类/字段/方法） | 通常可尝试；Spring 代理级变更（如已有 Bean 加 `@Transactional`）需重启 | 不支持 | 重启后生效 |
| 父类 / 接口切换 | 不支持（预检阻断或 HSA 报 `attempted to change superclass or interfaces`） | 不支持 | 重启后生效 |
| 类修饰符变更 | 预检阻断 | 预检阻断 | 重启后生效 |
| 静态初始化器 `<clinit>` 变更/新增 | 预检阻断（`static_initializer_change`） | 预检阻断 | 重启后生效 |
| 删除类 / 重命名 | 不支持（HSA 不监听 DELETE） | 不支持 | 重启后生效 |
| 资源文件（properties/yml 等） | 不支持（`resource_change`） | 不支持 | 重启后生效 |
| 编译失败 | publish 保持不变 | 同左 | 同左 |

## L1 判定细节

- 启动时校验：`Loading Hotswap agent` / `Starting HotswapAgent` 出现在 `app.log` 或 `hotswap-agent.log`。
- **canary**：touch publish 中主类 `.class`，最多 8s 等待 `Reloading classes [<mainClass>] (autoHotswap)`；期间出现 `Fail to reload classes` 视为失败。canary 只证明自动重载通道激活。
- **apply**：
  - 预检（同步前）读取 publish 旧字节与新字节，阻断类名/父类/接口变化、类修饰符变化、`<clinit>` 变化。
  - 同步 publish 后记录 HSA 日志偏移，轮询新日志中的 `Reloading classes [...] (autoHotswap)`、`add new spring bean '...'`、`Fail to reload classes [...] ... msg is ...`。
  - 出现证据后等待 `springReloadDelayMs + 300ms`（默认 1600+300ms）以收集后续错误/Bean 日志。
  - 有 HSA 错误 → `restart_required`（category `hierarchy_change` 或 `unsupported_structural_change`），dirty。
  - 无错误 → `triggered`，`confirmations` 列出证据（`hsa_autoHotswap_reloading` / `hsa_new_spring_bean`）；若完全没有证据（类可能尚未被加载）会带 `notes` 提示，仍需行为验证。
  - `triggered` 永远不是 `applied`；`verified=false`，nextAction `verify_behavior`。加 `--verify` 后由 CLI 合并行为验证并输出 `verified:true/false`。

## L2 判定细节

- 预检（同步前）：对每个修改的 `.class` 用 `ClassFile` 解析并比较：
  - 忽略方法体 Code；比较类名、父类、接口、类/字段/方法修饰符、类/字段/方法注解、字段 ConstantValue、`<clinit>` 代码哈希。
  - 任何差异：`compatible=false`，给出 `incompatible[{class,category,reasons}]` → 同步 publish 后返回 `restart_required`。
  - 新增类直接 `structural_change` 不兼容（`class added`）。
- 通过预检后调用 agent `APPLY 0 <fqcn>`：
  - 全部 `OK` → `applied`，`confirmation=redefineClasses_ok`。
  - 混合 `OK` 与失败 → `partial`，dirty。
  - 全部 `NOT_LOADED` → `triggered`（`bytes_published_not_loaded`；新字节在 publish，首次加载生效），dirty=false。
  - 全部 `REJECTED` → `rejected`；`RESTART_REQUIRED`/解析错误 → `restart_required`；dirty=true。
- agent 内部还会用反射对比结构（`structural=reject`），失败返回 `RESTART_REQUIRED <fqcn> <diff>`；JVM `UnsupportedOperationException` 返回 `REJECTED <fqcn> <root cause>`。
- agent 监听通配随机端口但只接受回环来源连接；CLI 连接依次尝试 IPv4/IPv6 回环，兼容仅 IPv4、仅 IPv6 与双栈环境。

## 状态与 dirty

- `dirty=true`：上次 `apply` 为 `partial`/`rejected`/`restart_required`。后续 `apply` 默认返回 `restart_required(category=dirty_session)`，防止在不一致状态上继续叠加。
- 解除 dirty：`liven restart`（成功后新会话 `dirty=false`）；或 `apply --force` 强制尝试；或 `apply --auto-restart`（dirty 时直接重启并返回 `applied`/`restart_performed`）。
- `--auto-restart` / `autoRestartOnUnsupported`：当 apply 结果为需重启时，自动 stop+start（复用已同步的 publish），返回 `status=applied`、`confirmation=restart_performed`、`originalStatus`/`originalCategory`，exit 0。

## 启动状态（up / start / detach / status）

- `up`：
  - 存活会话 → `running` + `reused:true`；
  - 正在 detached 启动（`progress.json` 为 `starting` 且 `workerPid` 存活）→ `starting` + `reused:true` + `phase`/`detail`/`elapsedMs`，`nextAction=liven status --wait`；
  - 否则等同 `start`。
- `start`：存活会话返回 `already_running`（exit 2）；detached worker 启动中返回 `already_starting`（exit 2）。
- `up --detach` / `start --no-wait`：写 `progress.json`（`phase=spawning`），spawn `__start-worker`，返回 `status=starting`、`detached:true`、`pid=workerPid`、`progressFile`、`workerLog`。父进程只会在进度仍为 `starting` 时写入 `workerPid`，不覆盖已完成的 `done`/`failed`。
- `status --wait [--timeout N]`：启动中每 500ms 轮询，直到 `running`（exit 0）或 `start_failed`（exit 3）；默认超时 `max(30, startTimeoutSec+15)`。
- 同步启动（非 detach）：stderr 每 5s 输出 `[liven] waiting_ready: elapsed=... last=...`，并刷新 `progress.json`（含 `appPid`/`workerPid`/`phase`/`elapsedMs`）。
- 启动失败会在 `progress.json` 写入 `status=failed` 与 `phase`（如 `compile_error`、`port_in_use`），`status --wait` 返回 `start_failed` 且保留 `phase`/错误字段。
- `stop` 可在没有 session 时取消正在启动的 worker/app（终止进程树并清理 `progress.json`）。

## 合并验证（--verify）与 verify

- `runVerify` 依次检查：
  1. 进程存活（pid + 启动标识）；
  2. 监听端口可连接；
  3. 层健康（L1 HSA 启动标记 / L2 agent `STATUS`）；
  4. `healthUrl`（会话或配置）；
  5. HTTP 断言：`verifyUrl`/`--url` 与 `verifyExpect`/`--expect`（GET 响应体包含期望文本；未配 expect 时 2xx/3xx 即通过）；
  6. 自定义 `verifyCommand`：退出码 0 视为通过；cwd 为模块目录，超时 `verifyTimeoutSec`（默认 30），注入 `LIVEN_BASE_URL`/`LIVEN_PORT`/`LIVEN_PID`/`LIVEN_LAYER`/`LIVEN_SESSION_FILE`/`LIVEN_APP_LOG`/`LIVEN_MODULE_DIR`。
- 没有任何行为级检查时仍执行基础检查并返回 `no_behavior_check_configured` 警告。
- `liven verify` 失败返回 `verify_failed`（exit 3），`checks` 列出每项 `{name,ok,detail}`。
- `apply --verify`：在所有成功出口执行验证；成功附加 `verified:true` 与 `verification`；失败保留 `applyStatus`，输出 `status=verify_failed`、`ok=false`、`exitCode=3`。热替换本身失败（exit 4 等）不执行验证。

## watch 语义

- 需要存活会话，否则 `not_running`（exit 3，nextAction `liven up`）。
- 监听启动模块与同 reactor 模块源码/资源目录、`watchPaths` 与存在的 `extraClasspath` 目录；忽略构建输出与 VCS/IDE 目录。
- 变化后等待 debounce 稳定，再调用与 CLI 相同的 apply（透传 `--verify`/`--auto-restart`/`--force`/`--url`/`--expect`）；输出 NDJSON 事件 `watch_started`/`change`/`apply_result`/`watch_stopped`。
- 编译失败不退出，继续监听后续修改；`--once` 首次 apply 后结束并返回其退出码；`--max-applies N` 限制 apply 次数；会话停止后退出。

## 选择与回退

- `layer=auto`：候选顺序为 L1（tested，或 experimental 且 `allowExperimental`）→ L2 → L3；启动阶段失败（canary 超时/HSA 未加载/agent 未就绪/启动超时等）会清理进程并尝试下一候选，`fallbacks` 记录每层失败原因。
- 显式 `--layer`/配置 `layer=L1|L2|L3`：不可用直接返回 `unsupported_layer`（exit 2），启动失败直接 `start_failed`（exit 3），不回退。
- `restart` 默认沿用会话 layer；`--layer` 可换层；`--build` 重新编译并全量同步 publish。
