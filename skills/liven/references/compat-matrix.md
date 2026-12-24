# 兼容矩阵与配置

## 已验证组合（liven 1.1.0，2026-12-23）

| 运行环境 | 构建 | Spring Boot / 形态 | L1 | L2 | L3 |
|---|---|---|---|---|---|
| JBR 21.0.13.1，Windows | Maven | Boot 2.7.18（release 8/17） | tested | tested | tested |
| JBR 21.0.13.1，Windows | Maven 多模块（单层聚合） | Boot 3.2.12 | tested | tested | tested |
| JBR 21.0.13.1，Windows | Maven / Maven 多模块 | Boot 3.5.0 | tested | tested | tested |
| JBR 21.0.13.1，Windows | Maven | Boot 4.0.1 | tested | tested | tested |
| JBR 17.0.14 / 25.0.5.1，Windows | Maven | Boot 3.5.0 | tested | - | - |
| 标准 JDK 8 / 17 / 21，Windows / Linux | Maven（单层、嵌套多模块）/ Gradle（单、多项目） | 无 Spring HTTP 服务、Boot 2.7/3.5 | - | tested | tested |

- L1 只有符合以下全部条件才输出 `supportLevel=tested` 并允许 auto 选择：Windows + Maven +（JBR21 + Boot 2.7/3.2/3.5/4.0 或 JBR17/25 + Boot 3.5）+（多模块仅单层聚合且 JBR21）。其余无 blocker 组合（如 Boot 2.6、3.4、4.1、Gradle、嵌套多模块、Linux/macOS）为 `experimental`，需 `--allow-experimental` / `allowExperimental=true`。
- 已知 blocker：`boot1_unsupported`、`boot2_jbr25_incompatible`、`jbr_jdk_too_old`（JBR<17）、`runtime_is_not_jbr`、`jbr_enhanced_redefinition_unavailable`、`jbr_missing`、`hsa_missing`、`no_build_tool`、`main_class_not_found`。
- L2/L3：Windows 与 Linux（实测含 WSL Ubuntu）的 Maven/Gradle、单模块/单层多模块/嵌套 Maven 多模块/Gradle 多项目均为 `tested`；macOS 为 `experimental`（`platform_untested` 警告，CI 已配置但尚未本地实测）。
- L2 要求标准 JDK ≥ 8；JDK 7 及更早被 blocker 拒绝。
- 真实多模块项目（Boot 3.2.12，JDK21/JBR21，Maven 单层聚合）实测 L1/L2/L3、公共模块变更、新 Bean 与长 classpath；默认 `liven start` 自动选 L1 且 `supportLevel=tested`。
- Gradle 8.10.2 在 Windows 与 Linux 实测单项目与多项目（`tests/fixtures/gradle-plain`、`gradle-multi`）；Gradle 项目的 L1 未实测。

## 工具链准备

1. JBR（JetBrains Runtime）17/21/25，确认 `bin/java -XX:+AllowEnhancedClassRedefinition -version` 能正常退出。
2. HotSwapAgent 2.0.5（Maven Central `org.hotswapagent:hotswap-agent:2.0.5`，SHA-256 `85c1e1bea360303dabbc66e4a75e2de7630da5db401edbf3aaddb200bf970f77`）。
3. 运行 `liven setup`：
   - 自动发现本机 JBR（已登记指针、配置/环境变量、`JAVA_HOME`、`PATH`、JetBrains 常见安装目录），校验 JBR + enhanced redefinition + major≥17 后写 `~/.liven/tools/jbr/<major>/path.txt`（不复制 JBR）。
   - 若 `~/.liven/tools/hsa/2.0.5/hotswap-agent.jar` 缺失或校验不符，自动从 Maven Central 下载到临时文件，校验固定 SHA-256 后原子安装。
   - 将 HSA 同步到每个已登记 JBR 的 `lib/hotswap/hotswap-agent.jar` 槽位。
   - 支持 `--jbr-home <JBR目录>` / `--hsa-jar <jar>` 手动注册；`--offline`（不联网，仅检查/登记现有工具，缺失时警告 `hsa_missing_offline`）；`--force`（强制重新下载/覆盖）。
   - 也可用环境变量 `LIVEN_JBR_HOME`、`LIVEN_HSA_JAR` 或项目配置覆盖。

## 配置分层

优先级从低到高：

1. 全局 `~/.liven/config.json`（`LIVEN_HOME` 可覆盖根目录）
2. 项目根 `.liven.json`（不存在时兼容读取旧 `.hotdev.json`）
3. 启动模块目录 `.liven.json`
4. 项目根 `.liven.local.json`（机器本地，建议 gitignore）
5. 模块目录 `.liven.local.json`
6. CLI 参数

合并规则：标量后者覆盖；数组追加去重；对象/`env` 按键递归合并。`liven config` 返回 `configFiles` 与生效值；`liven init` 生成最小 `.liven.json`（不覆盖已有配置，`--force` 覆盖）。

## `.liven.json` 字段

```json
{
  "module": "platform/app",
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
  "mavenArgs": [],
  "gradleExecutable": "gradle",
  "gradleArgs": [],
  "jvmArgs": [],
  "programArgs": [],
  "springProfiles": [],
  "env": {},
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

- `javaHome` 默认既是构建 JDK 也是 L2/L3 运行 JDK；`buildJavaHome` 只影响 Maven/Gradle 构建。JDK 8 运行 + `--release 8` 编译必须分开指定。
- `port`（>0）会作为 `--server.port=<port>` 传入；否则从 `application.properties|yml` 与启动日志解析；Spring Boot 未配置时按 8080 做端口冲突预检。`contextPath` 配置优先于日志解析。
- `readyPattern` 为 Java 正则，匹配 `app.log`；默认 Spring Boot 识别 `Started ... in ... seconds` / `Tomcat started on port` / `Netty started on port`。
- `springProfiles` 同时设置环境变量 `SPRING_PROFILES_ACTIVE` 并追加 `--spring.profiles.active=...`。
- 多模块：`module` 指向启动模块相对路径（支持嵌套如 `platform/app`）；Maven 递归解析根 pom 的 `<modules>` 并用 `-pl <module> -am` 构建；publish 合并本模块与所有 reactor 模块的 `target/classes`（本模块优先）。Gradle 递归扫描子项目构建输出并按项目路径定位任务。
- 构建工具发现：优先配置/wrapper（`mvnw(.cmd)`、`gradlew(.bat)`）→ `MAVEN_HOME`/`PATH`；Maven 工作目录为模块目录，会自动读取 `.mvn/maven.config` 并继承 `MAVEN_OPTS`/`MAVEN_ARGS`。
- `verifyCommand` 可为字符串（引号感知拆分）或字符串数组；`verifyUrl`/`verifyExpect` 做 HTTP 响应体包含断言；`verifyTimeoutSec` 默认 30。
- `verifyCommand` 注入环境变量：`LIVEN_BASE_URL`、`LIVEN_PORT`、`LIVEN_PID`、`LIVEN_LAYER`、`LIVEN_SESSION_FILE`、`LIVEN_APP_LOG`、`LIVEN_MODULE_DIR`。
- `extraClasspath` 中存在的目录会加入运行 classpath、publish snapshot 与 watch 范围（外部已编译模块变更可检测）。

## CLI 选项速查

通用：`--project <dir>`、`--module <rel>`、`--layer auto|L1|L2|L3`、`--allow-experimental`、`--main-class <fqcn>`、`--java-home <dir>`、`--build-java-home <dir>`、`--jbr-home <dir>`、`--jbr-major <n>`、`--hsa-jar <path>`、`--port <n>`、`--context-path <path>`、`--health-url <url>`、`--ready-pattern <re>`、`--maven-arg <arg>`（可重复）、`--jvm-arg <arg>`（可重复）、`--program-arg <arg>`（可重复）、`--extra-classpath <path>`（可重复）、`--verbose`。

命令专属：
- `up`/`start`：`--detach`、`--no-wait`
- `status`：`--wait`、`--timeout <sec>`
- `apply`：`--verify`、`--auto-restart`、`--force`、`--url <url>`、`--expect <text>`
- `verify`：`--url <url>`、`--expect <text>`、`--verify-command <cmd>`（可重复）、`--verify-url <url>`、`--verify-expect <text>`、`--verify-timeout <sec>`
- `watch`：`--verify`、`--auto-restart`、`--force`、`--url`、`--expect`、`--interval <ms>`（别名 `--watch-interval`）、`--debounce <ms>`（别名 `--watch-debounce`）、`--once`、`--max-applies <n>`、`--watch-path <path>`（可重复）
- `restart`：`--build`、`--layer <L>`
- `logs`：`--lines N`、`--err`、`--agent`、`--stream`、`--from-start`
- `setup`：`--jbr-home <dir>`、`--hsa-jar <path>`、`--offline`、`--force`

## 设置与状态目录

- skill 分发包内置 `skills/liven/bin/liven.jar`（wrapper 优先使用它）；可选全局入口 `~/.liven/bin/liven.jar` 及 `liven.cmd` / `liven.sh`
- `~/.liven/tools/jbr/<major>/path.txt`、`~/.liven/tools/hsa/<version>/hotswap-agent.jar`
- `~/.liven/projects/<sha1(realpath(root)+"::"+module)[:16]>/`：`publish/`、`session.json`、`progress.json`、`lock`、`cp.txt`、`app.log`、`app.err.log`、`hotswap-agent.log`、`build.log`、`worker.log`、`launch-args.txt`、L2 的 `agent-config.properties`/`agent-handshake.properties`
- 可用 `LIVEN_HOME` 覆盖根目录（默认 `~/.liven`）。
- 退出码：0 成功；2 用法/配置/不支持/已运行或启动中/`port_in_use`；3 编译/启动/验证/无会话；4 `restart_required`/`partial`/`rejected`；5 锁/状态/agent 通信错误。
