# Phase 0 原始证据摘录

以下为 2026-12-21 本机实验的关键日志/输出摘录；完整日志在 `work/`（gitignore）。

## P0-1 / P0-2 / P0-3：JBR21 + HSA 2.0.5 + Boot 2.7.18

启动日志（`work/run1/app.log` 摘录）：

```text
HOTSWAP AGENT: ... INFO (org.hotswap.agent.HotswapAgent) - Loading Hotswap agent 2.0.5 - unlimited runtime class redefinition.
Starting HotswapAgent 'E:\File\self\github\java-hot-dev\tools\jbr-21\lib\hotswap\hotswap-agent.jar'
HOTSWAP AGENT: ... INFO (org.hotswap.agent.config.PluginRegistry) - Plugin 'org.hotswap.agent.plugin.hotswapper.HotswapperPlugin' initialized in ClassLoader 'jdk.internal.loader.ClassLoaders$AppClassLoader@55f96302'.
HOTSWAP AGENT: ... INFO (org.hotswap.agent.plugin.spring.SpringPlugin) - Spring plugin initialized - Spring core version '5.3.31'
HOTSWAP AGENT: ... INFO (org.hotswap.agent.plugin.tomcat.TomcatPlugin) - Tomcat plugin initialized - Tomcat version '9.0.83.0'
Tomcat started on port(s): 18080 (http) with context path ''
Started HelloApplication in 5.56 seconds (JVM running for 6.904)
```

方法体热替换（HelloService v1→v2）：

```text
HOTSWAP AGENT: 16:37:36.969 RELOAD (org.hotswap.agent.config.PluginManager) - Reloading classes [com.example.hotdev.HelloService] (autoHotswap)
```

发布后 99ms 内 `GET /hello` 返回 `v2`。无“重定义成功”专用日志。

canary（touch `HelloApplication.class` 5 次）：

```text
Reloading classes [com.example.hotdev.HelloApplication] (autoHotswap)  # 258/237/354/240/372 ms
SpringBeanReload ... no change, ignore reloading ...                    # 2.0–2.25 s
```

## P0-4：编译失败与删除

编译失败（HelloService 改 v5 且 HelloController 缺分号）：

```json
{"status":"compile_error","exitCode":1,"output":"... HelloController.java:[28,27] 需要';' ..."}
```

- publish 目录哈希全部未变；`/hello2` 仍返回 `v4`
- `target/classes` 只剩 `application.properties`（Maven compiler 3.10.1 清空 class 输出）

删除 `GreetingController.java` 后：

```json
{"status":"published","deleted":["com\\example\\hotdev\\GreetingController.class"]}
```

- 运行中 `GET /ping` 仍返回 200 `pong-1`（HSA 不监听 DELETE）

## P0-5：JBR21 enhanced redefinition 边界

失败（改父类 BaseA→BaseB）：

```text
HOTSWAP AGENT: 16:39:53.291 ERROR (org.hotswap.agent.config.PluginManager) - ... Fail to reload classes [com.example.hotdev.HelloService] (autoHotswap), msg is java.lang.UnsupportedOperationException: class redefinition failed: attempted to change superclass or interfaces
```

- 运行时 `/meta` 仍 `super=com.example.hotdev.BaseA`，`/hello=v3`
- 恢复 `extends BaseA` + message v4 后再次 reload 成功（2.0.5 已修复 #688）
- 通过的标准能力：移除接口、加字段/方法、加父类、加接口
- 通过 L2 原型 + JBR21 `-XX:+AllowEnhancedClassRedefinition`（标准 `Instrumentation.redefineClasses`）：
  - 加字段 `jcount` + 方法 `jcountValue()` → `OK (structural attempted: fields ...)`，`/meta` 可见
  - 加接口 `java.io.Serializable` → `OK`
  - 改父类 BaseA→BaseB → `REJECTED ... UnsupportedOperationException: class redefinition failed: attempted to change superclass or interfaces`

## P0-6 / P0-7：Spring 刷新与 Boot 3.5 / 4.0

Boot 2.7（JBR21 + HSA 2.0.5）：

- 新 `GreetingService` + `GreetingController`（`/ping`）：1761ms 生效；日志 `add new spring bean 'greetingController' ...`
- 改已有 `@RequestMapping("/hello")` → `/hello2`：2040ms 生效，旧 `/hello` 404
- 新 `DemoConfig` `@Bean`：`/bean`=bean-v1；改方法体后 `/bean`=bean-v2（2029ms）
- 新 `EventService` `@EventListener`：`/event` count 1→2
- 新 `SchedService` `@Scheduled`：加 `@EnableScheduling` 重启后 `/sched` 计数增长；改 fixedRate 300→2000 后节奏变慢
- 已有 `GreetingService` 加 `@Transactional`：`/tx` 仍 `greetingProxy=false`（需重启）
- `LOGFILE` 重启被覆盖：553,718B → 759B

Boot 3.5.0（JBR21 + HSA 2.0.5，Spring 6.2.7 / Tomcat 10.1.41.0）：

- canary 383ms；方法体 v5→v6 `/hello2` 249ms；新控制器 `/new35` 1792ms，`add new spring bean 'new35Controller'`

Boot 4.0.1（JBR21 + HSA 2.0.5，Spring 7.0.2 / Tomcat 11.0.15.0）：

- 方法体 v5→v7 `/hello2` 208ms；新控制器 `/new40` 1772ms，`add new spring bean 'new40Controller'`

## P0-8：JBR 17 / JBR 25（Boot 3.5.0）

- JBR 17.0.14：启动正常；canary 331ms；新控制器 `/new17` 1862ms
- JBR 25.0.5.1：启动正常；canary 467ms；方法体 v9→v10 314ms；新控制器 `/new25` 142ms

## P0-9：L2 原型

产物：`phase0/l2-prototype/hotdev-agent.jar`（Java 8 字节码，`Premain-Class: com.example.hotdev.agent.HotdevAgent`）

| 运行环境 | 变更 | 结果 |
|---|---|---|
| JDK 1.8.0_402 + Boot 2.7 | 方法体 v5→v6 | `OK`，client 236ms（含 JVM 启动），`/hello2`=v6 |
| JDK 1.8.0_402 + Boot 2.7 | 加字段+方法 | `RESTART_REQUIRED ... fields [tag:...] -> [count:I, tag:...]`，运行时不改 |
| JDK 17.0.11 + Boot 2.7 | 方法体 v6→v7 | `OK`，184ms，`/hello2`=v7 |
| JDK 21.0.9 + Boot 2.7 | 方法体 v7→v8 | `OK`，187ms，`/hello2`=v8 |
| JDK 21.0.9 + Boot 3.5 | 方法体 v6→v9 | `OK`，182ms，`/hello2`=v9 |
| JBR 21 + Boot 3.5 + `structural=attempt` | 加字段/方法/接口 | `OK`，`/meta` 可见新成员/接口 |
| JBR 21 + Boot 3.5 + `structural=attempt` | 改父类 | `REJECTED ... attempted to change superclass or interfaces`，运行时不变 |

## P0-10：Windows 长 classpath

- `@argfile`：classpath 字符串长度 47,073，argfile 47,279 字节；JBR21 启动成功，`/hello2`=v10
  - 反斜杠路径首次失败：`ClassNotFoundException: com.example.hotdev.HelloApplication`；改为 `/` 后成功
- JDK 8 pathing jar：manifest `Class-Path: file:/E:/.../publish/ file:/D:/.../*.jar ...`，按 70 字节硬切续行（56 行 manifest）；`java -javaagent:... -cp pathing.jar ...` 启动成功，`/hello2`=v8

## P0-11：随机端口/context-path

```text
Tomcat started on port 54235 (http) with context path '/ctx'
Started HelloApplication in 3.947 seconds (process running for 4.998)
```

`GET http://127.0.0.1:54235/ctx/hello2` → `v10`

## P0-14：JDK 8 L3 冒烟

`java -cp "<publish>;<cp.txt>" com.example.hotdev.HelloApplication --server.port=18082`（无 agent）

```text
Started HelloApplication in 8.599 seconds (JVM running for ...)
Tomcat started on port(s): 18082 (http) with context path ''
```

`/hello2` 返回 `v5`（当时夹具值）。
