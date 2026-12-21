# Phase 0 —— 事实钉死 spike 结果

日期：2026-12-21　平台：Windows 11 x64　所有实验均在本机执行，未修改任何公司项目。

## 结论摘要

Phase 0 清单（P0-1..P0-14）的核心项已验证，**L1 测试组合成立**，但需按实测结果修正 v0.2 的若干假设：

1. **L1（JBR + HotSwapAgent 2.0.5）在 Boot 2.7、3.5、4.0 上均可用**（方法体、新增 Controller/Bean/路由、部分 Spring 元数据刷新），不只是 Boot 2.7；此前设计里“Boot 4 禁用 L1”可放宽为候选（需更多边界测试）。
2. **JBR 17、21、25 都可运行 HSA 2.0.5**（在 Boot 3.5 上实测 canary/方法体/新 Controller 全部通过）。
3. **JBR 21 下标准 `Instrumentation.redefineClasses` 也具备结构级能力**（加字段/方法/接口、加父类均可；**修改父类/接口仍被 JVM 拒绝**）。这意味着 L2 在 JBR 上可以超出“仅方法体”，但 Spring 元数据仍不会刷新。
4. **删除/重命名源码后运行中的 bean/路由不会消失**（HSA 不监听 DELETE）；必须归为 `restart_required`。
5. **对已有 bean 新增 `@Transactional` 不会生成代理**（需重启）；新增 `@Bean`、`@EventListener`、`@Scheduled`（配合 `@EnableScheduling`）、改 `@RequestMapping` 路径在测试中生效。
6. **编译失败时发布目录不受影响**；Maven compiler 3.10.1 编译失败会清空 `target/classes`（只剩资源文件），因此应用仅挂发布目录（publish）是隔离编译产物与运行 classpath 的关键。
7. **`-DautoHotswap=true` + fatjar 无需生成 `hotswap-agent.properties` 即可生效**（根 classloader 使用 jar 内默认配置；系统属性可用）。
8. **HSA 的 `Reloading classes [...] (autoHotswap)` 只是触发日志，不是成功日志**；没有成功专用 INFO 日志，canary 只能证明自动重载通道激活，最终仍需行为验证。
9. **Windows 两个构建/启动细节**：Java `@argfile` 中反斜杠是转义符，classpath 必须用 `/`；JDK 8 长 classpath 用 manifest `Class-Path` 的 pathing jar，manifest 续行需按 70 字节硬切且不能丢字符。
10. 优先级结论：Phase 0 中 **P0-3 / P0-4 / P0-6 均通过**，按 v0.2 约定 L1 可启用。

## 环境与工具链

- OS：Windows 11 x64；Git Bash / PowerShell 5.1
- JBR 21：`tools/jbr-21/` — `21.0.13.1+1-1163.136-nomod`（SHA-512 已核对）
- JBR 17：`tools/jbr-17/` — `17.0.14`（SHA-512 已核对）
- JBR 25：`tools/jbr-25/` — `25.0.5.1`（SHA-512 已核对）
- HotSwapAgent 2.0.5：`tools/hotswap-agent-2.0.5.jar`（Maven Central，SHA-256 `85c1e1bea360303dabbc66e4a75e2de7630da5db401edbf3aaddb200bf970f77`），分别拷入 `tools/jbr-{17,21,25}/lib/hotswap/hotswap-agent.jar`
- Maven：3.9.6；构建命令必须带 `-s D:/WorkLocal/HuanJ/maven/settings-onelink.xml -Dmaven.repo.local=D:/WorkLocal/HuanJ/maven/repo`（离线 `-o` 会因 `_remote.repositories` 源 id 不一致失败）
- JDK：21.0.9（默认编译）、17.0.11、1.8.0_402（L2/L3 跨版本测试）

## 逐项结果

| 项 | 状态 | 结果与证据（详见 `results/phase0-evidence.md`） |
|---|---|---|
| P0-1 JBR21+HSA2.0.5+Boot2.7 启动 | 通过 | `Loading Hotswap agent 2.0.5`、`Starting HotswapAgent '<jbr>/lib/hotswap/hotswap-agent.jar'`、HotswapperPlugin/SpringBootPlugin/SpringPlugin/TomcatPlugin 初始化；Spring 5.3.31 / Tomcat 9.0.83；`/hello2` 正常 |
| P0-2 `-DautoHotswap=true` + fatjar 无生成 properties | 通过 | v1→v2：`Reloading classes [com.example.hotdev.HelloService] (autoHotswap)`，发布后 99ms 内 `/hello` 返回 v2；Tomcat 子 loader 复用父 jar 的 `hotswap-agent.properties` |
| P0-3 canary | 通过 | touch `HelloApplication.class` 连续 5 次：237–372ms 出现 Reloading；SpringBeanReload 2.0–2.25s；JBR17 331ms、JBR25 467ms；均无错误 |
| P0-4 publish 隔离/编译失败/删除 | 通过（部分项说明） | 编译失败时 `compile-publish.ps1` 返回 `compile_error`、publish 未变、`/hello2` 仍 v4；Maven 编译失败清空 `target/classes`（只剩 `application.properties`）；删除 `GreetingController.java` 后 target/publish 已删除该 class，但运行中 `/ping` 仍 200 → 删除/重命名必须 `restart_required`；`no_changes` 分支未单测 |
| P0-5 失败语义/JBR 结构边界 | 通过 | JBR21：移除 `implements Marker` 成功（interfaces=[]）；加字段/方法成功；加父类 BaseA 成功；加接口 Serializable 成功；改父类 BaseA→BaseB 失败：`UnsupportedOperationException: class redefinition failed: attempted to change superclass or interfaces`，运行时保持旧父类；失败后恢复并再次 reload 成功（2.0.5 #688 已修复） |
| P0-6 Spring 刷新 | 通过（有边界） | 新 `@Service`+新控制器路由 1761–1862ms 生效；改已存在 `@RequestMapping` 路径成功（旧路径 404）；新 `@Bean`/改 `@Bean` 方法体成功（bean-v1→v2）；新 bean `@EventListener` 生效；新 `@Scheduled` 与修改 fixedRate 生效（需 `@EnableScheduling`，重启后验证）；**已有 bean 加 `@Transactional` 不生成代理** → 需重启；新 `TxService` 在加 `@EnableTransactionManagement` 并重启后代理生效 |
| P0-7 Boot 3.5 / Boot 4.0 边界 | 通过（超出保守假设） | Boot 3.5.0（Spring 6.2.7/Tomcat 10.1.41）：canary 383ms、方法体 249ms、新控制器 1792ms；Boot 4.0.1（Spring 7.0.2/Tomcat 11.0.15）：方法体 208ms、新控制器 1772ms；均无错误（仅测基础 L1，完整 Spring 元数据矩阵仍建议补齐） |
| P0-8 JBR17 / JBR25 | 通过 | JBR17 + Boot 3.5：启动正常、canary 331ms、新控制器 1862ms；JBR25 + Boot 3.5：启动正常、canary 467ms、方法体 314ms、新控制器 142ms（轮询命中） |
| P0-9 L2 自研原型 | 通过（原型阶段） | `phase0/l2-prototype`（Java 8 兼容，`--release 8`）；JDK 8/17/21 + Boot 2.7 方法体 redefine OK（client 含 JVM 启动 184–236ms）；Boot 3.5 + JDK21 方法体 OK（182ms）；标准 JDK 结构变更被预检拦截为 `RESTART_REQUIRED`；JBR21 下 `structural=attempt` 加字段/方法/接口成功，改父类被 JVM `REJECTED`；无 Spring 元数据刷新（已知限制，V1 L2 仅承诺方法体） |
| P0-10 Windows 长 classpath | 通过 | `@argfile` 47,073 字符 classpath（含 500 个占位路径）在 JBR21 启动成功，**反斜杠需转 `/`**；JDK8 pathing jar（manifest `Class-Path: file:/...`，70 字节硬切续行）启动成功并接 L2 agent |
| P0-11 端口/就绪/进程（部分） | 部分通过 | `--server.port=0 --server.servlet.context-path=/ctx` → 解析 `Tomcat started on port 54235 (http) with context path '/ctx'`，`/ctx/hello2` 正常；多次停止/重启端口均释放；进程树/启动失败清理/crash loop 限制留待 CLI 实现时测试 |
| P0-12 DevTools/环境变量/stdout | 未测（后移 Phase 1/2） | 设计保留检测与禁用 L1/结构化 JSON 输出约束；PowerShell 实测 `Invoke-WebRequest` 对拒绝端口较慢，就绪判断以日志轮询为主 |
| P0-13 HSA 日志/多 classloader | 通过（观察项） | `LOGFILE` 每次 JVM 启动覆盖（553,718B→759B）；控制台默认同时输出 HSA 日志（app.log 可搜）；`-DLOGGER=debug` 日志巨大（约 670KB 启动日志）；Tomcat 子加载器使用父 jar 的 properties |
| P0-14 JDK8 L3 冒烟 | 通过 | JDK 1.8.0_402 + Boot 2.7.18（release 8）直接 `java -cp`（无 agent）：Started 8.599s，Tomcat 9.0.83，`/hello2`=v5 |

## 对 v0.2 设计与后续实现的修正建议

1. **兼容矩阵更新**：Boot 3.5/4.0 与 JBR17/25 基础 L1 已验证，可从“默认禁用/仅实验”上移为“实验支持（需补全测试）”；Boot 4 + JBR25 组合尚未测。
2. **`restart_required` 分类补强**：删除/重命名源码、资源/配置变化、改父类/接口、修改已有 bean 的代理类注解（如 `@Transactional`）等都应直接 `restart_required`；不能只依赖 JVM redefine 是否抛异常。
3. **`applied` 判定**：HSA 的 Reloading 行仅代表已触发；`--verify` 仍需做行为请求；`spring bean add` 可用作新 bean 生效的辅助证据，但不可作为通用成功判定。
4. **canary 方案**：touch 主类 class 文件即可验证 autohotswap 通道（无需改内容），实现时应同时验证 app 行为/日志且设超时（500ms 级）。
5. **编译/发布**：继续使用独立 publish 目录 + 编译成功后再同步；Maven 编译失败可能清空 target/classes，禁止把 target/classes 直接挂进应用 classpath。
6. **Windows 构建参数**：`@argfile` 写路径统一 `/`；JDK8 用 pathing jar（manifest 续行 ≤70 字节、按字符硬切、不丢空格/字符）；PowerShell 调 Maven 用 `cmd.exe /c` 或确保 `-D` 参数不被拆分。
7. **L2 原型**：已具备结构预检和 JBR 结构级探测基础；但 V1 仍只承诺方法体级；之后可把 JBR 上 `structural` 能力作为实验层开放。
8. **未完成测试**：P0-12、进程树/启动失败清理、多模块/Gradle/spring-boot:run、DevTools、完整 Spring 元数据矩阵与资源热更新留待 Phase 1–4/实现阶段；本阶段结论已足够决定 L1 启用。

## 复现方式（要点）

```powershell
# 1) 准备工具（一次性）：JBR 解压到 tools/jbr-{17,21,25}，HSA 放进 lib/hotswap/hotswap-agent.jar
# 2) 编译并同步到 publish 目录（示例）
& phase0/scripts/compile-publish.ps1 -Fixture phase0/fixtures/boot27-hello -PublishDir work/run1/publish
# 3) L1 启动（JBR21 + HSA）
tools/jbr-21/bin/java.exe -XX:+AllowEnhancedClassRedefinition -XX:HotswapAgent=fatjar `
  -DautoHotswap=true -DLOGFILE=work/run1/hotswap-agent.log `
  -cp "<publish>;<target/cp.txt 内容>" com.example.hotdev.HelloApplication
# 4) L2 启动（标准 JDK + 原型 agent）
java -javaagent:phase0/l2-prototype/hotdev-agent.jar=config=<agent-config.properties> `
  -cp "<publish>;<cp.txt>" com.example.hotdev.HelloApplication
```

更多原始证据（日志行、时间、响应）见 `phase0/results/phase0-evidence.md`。
