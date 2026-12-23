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
  - `triggered` 永远不是 `applied`；`verified=false`，nextAction `verify_behavior`。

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

## 状态与 dirty

- `dirty=true`：上次 `apply` 为 `partial`/`rejected`/`restart_required`。后续 `apply` 默认返回 `restart_required(category=dirty_session)`，防止在不一致状态上继续叠加。
- 解除 dirty：`liven restart`（成功后新会话 `dirty=false`）；或 `apply --force` 强制尝试；或 `apply --auto-restart`（dirty 时直接重启并返回 `applied`/`restart_performed`）。
- `--auto-restart` / `autoRestartOnUnsupported`：当 apply 结果为需重启时，自动 stop+start（复用已同步的 publish），返回 `status=applied`、`confirmation=restart_performed`、`originalStatus`/`originalCategory`，exit 0。

## 选择与回退

- `layer=auto`：候选顺序为 L1（tested，或 experimental 且 `allowExperimental`）→ L2 → L3；启动阶段失败（canary 超时/HSA 未加载/agent 未就绪/启动超时等）会清理进程并尝试下一候选，`fallbacks` 记录每层失败原因。
- 显式 `--layer`/配置 `layer=L1|L2|L3`：不可用直接返回 `unsupported_layer`（exit 2），启动失败直接 `start_failed`（exit 3），不回退。
- `restart` 默认沿用会话 layer；`--layer` 可换层；`--build` 重新编译并全量同步 publish。
