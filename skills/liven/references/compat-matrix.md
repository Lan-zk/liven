# 兼容矩阵与配置

## 已验证组合（Windows，liven 1.0.0，2026-12-23）

| JDK/JBR | Spring Boot | L1 | L2 | L3 |
|---|---|---|---|---|
| JBR 21.0.13.1 | 2.7.18（release 8/17） | tested | tested | tested |
| JBR 21.0.13.1 | 3.2.12（多模块 Maven） | tested | tested | tested |
| JBR 21.0.13.1 | 3.5.0 | tested | tested | tested |
| JBR 21.0.13.1 | 4.0.1 | tested | tested | tested |
| JBR 17.0.14 | 3.5.0 | tested | - | - |
| JBR 25.0.5.1 | 3.5.0 | tested | - | - |
| JDK 8 / 17 / 21 | 2.7.18 / 3.5.0 | - | tested（方法体） | tested |

- L1 只对表中组合输出 `supportLevel=tested` 并允许 auto 选择；其他组合（如 Boot 2.6、3.4、4.1）在无 blocker 时为 `experimental`，需 `--allow-experimental` / `allowExperimental=true`。
- 已知 blocker：`boot1_unsupported`、`boot2_jbr25_incompatible`、`jbr_jdk_too_old`（JBR<17）、`runtime_is_not_jbr`、`jbr_enhanced_redefinition_unavailable`、`jbr_missing`、`hsa_missing`、`no_build_tool`、`main_class_not_found`。
- 多模块 Maven（单层聚合，Windows）：JBR21 + L1、标准 JDK/JBR21 + L2/L3 已纳入 `tested`，可直接 `liven start` 自动选 L1（无需 `--allow-experimental`）；夹具 `common`+`app`（Boot 3.5.0）与真实多模块项目（Boot 3.2.12）均已验证方法体/新 Bean 应用与公共/依赖模块变更。上层聚合、多级嵌套、非 JBR21 多模块 L1 未验证，仍为 `experimental`。
- Gradle：构建路径已实现（`classes` + init script 输出 runtimeClasspath），未在本机实测，标记 `experimental`。
- 非 Windows：POSIX 分支已实现但未实测，doctor 会加 `non_windows_untested` 警告并将 L1 降为 experimental。
- L2 要求标准 JDK ≥ 8；JDK 7 及更早被 blocker 拒绝。

## 工具链准备

1. JBR（JetBrains Runtime）17/21/25，确认 `bin/java -XX:+AllowEnhancedClassRedefinition -version` 能正常退出。
2. HotSwapAgent 2.0.5（Maven Central `org.hotswapagent:hotswap-agent:2.0.5`，SHA-256 `85c1e1bea360303dabbc66e4a75e2de7630da5db401edbf3aaddb200bf970f77`）。
3. 注册：
   ```bash
   liven setup --jbr-home <JBR 目录> --hsa-jar <hotswap-agent-2.0.5.jar>
   liven setup    # 查看 ~/.liven/tools 下已登记 JBR/HSA
   ```
   - JBR 登记为 `~/.liven/tools/jbr/<major>/path.txt` 指针（不复制 JBR）。
   - HSA 安装到 `~/.liven/tools/hsa/2.0.5/hotswap-agent.jar`；L1 启动时会确保 `<JBR>/lib/hotswap/hotswap-agent.jar` 存在（缺失则从 HSA 源复制）。
   - 也可用环境变量 `LIVEN_JBR_HOME`、`LIVEN_HSA_JAR` 或项目配置覆盖。

## `.liven.json` 字段（兼容读取旧 `.hotdev.json`，`.liven.json` 优先）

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
  "startTimeoutSec": 120,
  "reloadTimeoutMs": 10000,
  "springReloadDelayMs": 1600,
  "autoRestartOnUnsupported": false
}
```

- 根目录与模块目录的 `.liven.json` 合并（后者覆盖）；CLI 参数优先级更高。
- `javaHome` 默认既是构建 JDK 也是 L2/L3 运行 JDK；`buildJavaHome` 只影响 Maven/Gradle 构建。JDK 8 运行 + `--release 8` 编译必须分开指定。
- `port`（>0）会作为 `--server.port=<port>` 传入；否则从 `application.properties|yml` 与启动日志解析。`contextPath` 配置优先于日志解析。
- `readyPattern` 为 Java 正则，匹配 `app.log`；默认 Spring Boot 识别 `Started ... in ... seconds` / `Tomcat started on port` / `Netty started on port`。
- `springProfiles` 同时设置环境变量 `SPRING_PROFILES_ACTIVE` 并追加 `--spring.profiles.active=...`。
- 多模块：`module` 指向启动模块相对路径；构建使用根 `pom.xml -pl <module> -am`；publish 合并本模块与兄弟模块 `target/classes`。

## CLI 选项速查

`--project <dir>`、`--module <rel>`、`--layer auto|L1|L2|L3`、`--allow-experimental`、`--main-class <fqcn>`、`--java-home <dir>`、`--build-java-home <dir>`、`--jbr-home <dir>`、`--jbr-major <n>`、`--hsa-jar <path>`、`--port <n>`、`--context-path <path>`、`--health-url <url>`、`--ready-pattern <re>`、`--maven-arg <arg>`（可重复）、`--jvm-arg <arg>`（可重复）、`--program-arg <arg>`（可重复）、`--extra-classpath <path>`（可重复）。

命令专属：`apply --auto-restart`、`apply --force`；`restart --build`、`restart --layer <L>`；`logs --lines N [--err] [--agent] [--stream]`；`verify --url <url> [--expect <text>]`；`setup [--jbr-home <dir>] [--hsa-jar <path>]`。

## 设置与状态目录

- skill 分发包内置 `skills/liven/bin/liven.jar`（wrapper 优先使用它）；可选全局入口 `~/.liven/bin/liven.jar` 及 `liven.cmd` / `liven.sh`（`cli/build.ps1 -Install` 生成）
- `~/.liven/tools/jbr/<major>/path.txt`、`~/.liven/tools/hsa/<version>/hotswap-agent.jar`
- `~/.liven/projects/<sha1(realpath(root)+"::"+module)[:16]>/`：`publish/`、`session.json`、`lock`、`cp.txt`、`app.log`、`app.err.log`、`hotswap-agent.log`、L2 的 `agent-config.properties`/`agent-handshake.properties`
- 可用 `LIVEN_HOME` 覆盖根目录（默认 `~/.liven`）。
