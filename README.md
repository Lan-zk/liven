# java-hot-dev

在 agent 对话中启动 Java / Spring Boot 项目并做热替换的开发工具（skill + CLI）。

当前进度：**Phase 0（事实钉死 spike）已完成**，结论与数据见 [`phase0/README.md`](phase0/README.md)；CLI 实现尚未开始。

## 目录

- `phase0/README.md` — Phase 0 清单（P0-1..P0-14）结果、设计修正建议与复现要点
- `phase0/results/phase0-evidence.md` — 关键日志、耗时与原始证据摘录
- `phase0/fixtures/` — Maven 单模块测试夹具
  - `boot27-hello/` — Spring Boot 2.7.18（release 17，完整 Spring 元数据实验）
  - `boot27-java8/` — Spring Boot 2.7.18（release 8，JDK 8 测试）
  - `boot35-hello/` — Spring Boot 3.5.0（release 17）
  - `boot40-hello/` — Spring Boot 4.0.1（release 17）
- `phase0/l2-prototype/` — 自研 L2 agent / client 原型（Java 8 字节码，`hotdev-agent.jar`）
- `phase0/scripts/compile-publish.ps1` — 编译与 publish 目录同步脚本（编译失败不污染 publish）
- `tools/`（gitignore）— JBR 17/21/25 与 HotSwapAgent 2.0.5（不进仓库）
- `work/`（gitignore）— 临时日志、运行目录

## 工具链（Phase 0 验证组合）

- JBR 21.0.13.1+1-1163.136（主测试底座）；JBR 17.0.14、JBR 25.0.5.1 已验证 HSA 2.0.5 基本可用
- HotSwapAgent 2.0.5（Maven Central，SHA-256 `85c1e1be…970f77`，放入 `<JBR>/lib/hotswap/hotswap-agent.jar`）
- JDK 21 编译；夹具按目标版本设置 `maven.compiler.release`（17 或 8）
- Spring Boot 2.7.18 / 3.5.0 / 4.0.1（均使用 `spring-boot-dependencies` BOM，无 parent 依赖；直接 `java -cp` 启动）

## 构建注意（Windows）

- Maven 构建需带 `-s D:/WorkLocal/HuanJ/maven/settings-onelink.xml -Dmaven.repo.local=D:/WorkLocal/HuanJ/maven/repo`
- Java `@argfile` 中路径反斜杠是转义符，classpath 需写成 `/`
- JDK 8 长 classpath 使用 manifest `Class-Path` 的 pathing jar（manifest 续行按 70 字节硬切）
