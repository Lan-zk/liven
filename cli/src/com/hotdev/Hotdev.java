package com.hotdev;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Command implementations. */
public final class Hotdev {
    private Hotdev() {}

    public static final class Outcome {
        public final Map<String, Object> json;
        public final int exit;
        public final String raw;

        public Outcome(Map<String, Object> json, int exit, String raw) {
            this.json = json;
            this.exit = exit;
            this.raw = raw;
        }
    }

    // ------------------------------------------------------------------ dispatch

    public static Outcome execute(String command, ProjectConfig cfg, Options opts) {
        if ("doctor".equals(command)) {
            Map<String, Object> report = Support.doctorReport(new ProjectContext(cfg));
            return new Outcome(report, Boolean.TRUE.equals(report.get("ok")) ? 0 : 2, null);
        }
        if ("setup".equals(command)) {
            return setup(cfg, opts);
        }
        ProjectContext ctx = new ProjectContext(cfg);
        if ("start".equals(command)) return start(ctx, opts);
        if ("apply".equals(command)) return apply(ctx, opts);
        if ("restart".equals(command)) return restart(ctx, opts);
        if ("stop".equals(command)) return stop(ctx, opts);
        if ("status".equals(command)) return status(ctx, opts);
        if ("logs".equals(command)) return logs(ctx, opts);
        if ("verify".equals(command)) return verify(ctx, opts);
        throw new HotdevException(2, "Unknown command: " + command);
    }

    // ------------------------------------------------------------------ start / stop / restart

    private static Outcome start(ProjectContext ctx, Options opts) {
        ctx.ensureStateDir();
        try (Session.Lock ignored = Session.Lock.acquire(ctx.lockFile)) {
            Session existing = Session.load(ctx.sessionFile);
            if (existing.exists()) {
                long pid = existing.lng("pid", 0);
                if (pid > 0 && ProcessManager.aliveWithStart(pid, existing.str("pidStart", ""))) {
                    Map<String, Object> extra = Json.map(
                            "status", "already_running",
                            "pid", pid,
                            "layer", existing.str("layer", ""),
                            "baseUrl", existing.str("baseUrl", ""),
                            "nextAction", "use restart/stop, or apply for incremental changes");
                    throw new HotdevException(2, "hotdev session already running (pid " + pid + ")", extra);
                }
                ctx.sessionFile.delete();
            }
            ctx.detectStatic();
            Map<String, Object> result = startInternal(ctx, opts, null, true);
            return new Outcome(result, 0, null);
        }
    }

    private static Outcome stop(ProjectContext ctx, Options opts) {
        ctx.ensureStateDir();
        try (Session.Lock ignored = Session.Lock.acquire(ctx.lockFile)) {
            Session s = Session.load(ctx.sessionFile);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            if (!s.exists()) {
                out.put("ok", true);
                out.put("status", "stopped");
                out.put("alreadyStopped", true);
                return new Outcome(out, 0, null);
            }
            long pid = s.lng("pid", 0);
            String pidStart = s.str("pidStart", "");
            boolean alive = pid > 0 && ProcessManager.aliveWithStart(pid, pidStart);
            if (alive) {
                stopProcess(pid, pidStart, s.integer("port", 0));
            }
            ctx.sessionFile.delete();
            out.put("ok", true);
            out.put("status", "stopped");
            out.put("pid", pid);
            out.put("wasRunning", alive);
            return new Outcome(out, 0, null);
        }
    }

    private static Outcome restart(ProjectContext ctx, Options opts) {
        ctx.ensureStateDir();
        try (Session.Lock ignored = Session.Lock.acquire(ctx.lockFile)) {
            Session s = Session.load(ctx.sessionFile);
            if (!s.exists()) {
                throw new HotdevException(3, "No active session; use 'hotdev start' first",
                        Json.map("status", "no_session"));
            }
            String layer = opts.has("layer") ? opts.get("layer", null) : s.str("layer", null);
            boolean build = opts.bool("build");
            long oldPid = s.lng("pid", 0);
            Map<String, Object> result = restartProcess(ctx, opts, s, build, layer);
            result.put("status", "restarted");
            result.put("previousPid", oldPid);
            return new Outcome(result, 0, null);
        }
    }

    private static Map<String, Object> restartProcess(ProjectContext ctx, Options opts, Session old, boolean build, String layer) {
        long pid = old.lng("pid", 0);
        if (pid > 0) {
            if (ProcessManager.aliveWithStart(pid, old.str("pidStart", ""))) {
                stopProcess(pid, old.str("pidStart", ""), old.integer("port", 0));
            }
        }
        ctx.sessionFile.delete();
        if (!build) {
            String mainClass = old.str("mainClass", "");
            File mainFile = new File(ctx.publishDir, mainClass.replace('.', '/') + ".class");
            if (!ctx.cpFile.isFile() || mainClass.isEmpty() || !mainFile.isFile()) {
                build = true; // nothing usable cached: fall back to a normal build+sync
            }
        }
        if (!build) {
            // keep previously compiled classpath and class roots
            ctx.reloadClasspathFromFile();
            ctx.refreshClassRootsForExternal();
        }
        Map<String, Object> result = startInternal(ctx, opts, layer, build);
        return result;
    }

    private static void stopProcess(long pid, String pidStart, int port) {
        if (!ProcessManager.aliveWithStart(pid, pidStart)) return;
        ProcessManager.killTree(pid, false);
        if (!ProcessManager.waitExit(pid, 3000)) {
            ProcessManager.killTree(pid, true);
            ProcessManager.waitExit(pid, 5000);
        }
        if (port > 0) ProcessManager.waitPortClosed("127.0.0.1", port, 5000);
    }

    /** Start the app; tries layers in fallback order when layer is auto. */
    private static Map<String, Object> startInternal(ProjectContext ctx, Options opts, String forcedLayer, boolean buildFirst) {
        ctx.ensureStateDir();
        ProjectConfig cfg = ctx.cfg;
        if (ctx.springBootVersion == null) ctx.detectStatic();

        ProjectContext.BuildResult build = null;
        if (buildFirst) {
            build = ctx.build(true);
            if (!build.ok) {
                Map<String, Object> extra = Json.map(
                        "status", "compile_error",
                        "reason", build.reason,
                        "exitCode", build.exit,
                        "buildCommand", build.command,
                        "buildOutput", build.output,
                        "nextAction", "fix compile errors, then run apply or start again");
                throw new HotdevException(3, "Compile failed (" + build.reason + ")", extra);
            }
        } else {
            if (ctx.classpathEntries.isEmpty()) ctx.reloadClasspathFromFile();
            if (ctx.classpathEntries.isEmpty()) {
                build = ctx.build(true);
                if (!build.ok) {
                    throw new HotdevException(3, "Classpath missing and compile failed (" + build.reason + ")",
                            Json.map("status", "compile_error", "reason", build.reason, "buildOutput", build.output));
                }
            }
        }
        ctx.detectStatic();
        String mainClass = ctx.mainClass();
        if (mainClass == null || mainClass.isEmpty()) {
            throw new HotdevException(2, "Cannot determine main class; set mainClass in .hotdev.json or --main-class",
                    Json.map("status", "no_main_class"));
        }

        Support.Evaluation ev = Support.evaluate(ctx);
        List<String> candidates = new ArrayList<String>();
        boolean auto = forcedLayer == null && (cfg.layer == null || "auto".equalsIgnoreCase(cfg.layer));
        if (!auto) {
            String requested = forcedLayer != null ? forcedLayer : cfg.layer;
            requested = requested == null ? "" : requested.toUpperCase();
            if (!requested.equals("L1") && !requested.equals("L2") && !requested.equals("L3")) {
                throw new HotdevException(2, "Unknown layer '" + requested + "' (expected L1, L2, L3, or auto)",
                        Json.map("status", "usage_error"));
            }
            Support.LayerEval le = ev.get(requested);
            if (!le.available) {
                Map<String, Object> extra = Json.map(
                        "status", "unsupported_layer",
                        "requestedLayer", requested,
                        "blockers", le.blockers,
                        "warnings", le.warnings,
                        "layers", Json.map("L1", ev.l1.toMap(), "L2", ev.l2.toMap(), "L3", ev.l3.toMap()),
                        "nextAction", "run doctor; provide required toolchain, use another layer, or --allow-experimental");
                throw new HotdevException(2, "Layer " + requested + " is not available: blockers=" + le.blockers, extra);
            }
            candidates.add(requested);
        } else {
            if (ev.recommendedLayer != null && ev.get(ev.recommendedLayer).available) candidates.add(ev.recommendedLayer);
            for (String l : new String[]{"L1", "L2", "L3"}) {
                if (ev.get(l).available && !candidates.contains(l)) candidates.add(l);
            }
            if (candidates.isEmpty()) {
                throw new HotdevException(2, "No available hot reload layer",
                        Json.map("status", "unsupported_project",
                                "layers", Json.map("L1", ev.l1.toMap(), "L2", ev.l2.toMap(), "L3", ev.l3.toMap())));
            }
        }

        List<Map<String, Object>> fallbacks = new ArrayList<Map<String, Object>>();
        Map<String, Object> lastFailure = null;
        for (String layer : candidates) {
            try {
                Map<String, Object> res = launchLayer(ctx, opts, layer, mainClass, ev);
                if (!fallbacks.isEmpty()) res.put("fallbacks", fallbacks);
                res.put("warnings", mergeWarnings(ev, layer, res));
                return res;
            } catch (StartFailure f) {
                lastFailure = Json.map(
                        "layer", layer,
                        "reason", f.reason,
                        "detail", f.getMessage(),
                        "logTail", f.logTail == null ? "" : f.logTail);
                fallbacks.add(lastFailure);
                if (!auto) break;
            }
        }
        Map<String, Object> extra = new LinkedHashMap<String, Object>();
        extra.put("status", "start_failed");
        extra.put("failures", fallbacks);
        extra.put("logTail", lastFailure == null ? "" : lastFailure.get("logTail"));
        throw new HotdevException(3, "Failed to start application", extra);
    }

    private static List<String> mergeWarnings(Support.Evaluation ev, String layer, Map<String, Object> res) {
        List<String> warnings = new ArrayList<String>();
        Support.LayerEval le = ev.get(layer);
        warnings.addAll(le.warnings);
        warnings.addAll(ev.warnings);
        Object lw = res.get("layerWarnings");
        if (lw instanceof List) {
            for (Object o : (List<?>) lw) {
                String s = String.valueOf(o);
                if (!warnings.contains(s)) warnings.add(s);
            }
        }
        res.remove("layerWarnings");
        return warnings;
    }

    private static final class StartFailure extends RuntimeException {
        final String reason;
        final String logTail;

        StartFailure(String reason, String message, String logTail) {
            super(message);
            this.reason = reason;
            this.logTail = logTail;
        }
    }

    /** Launch one layer; on success writes session and returns start result. */
    private static Map<String, Object> launchLayer(ProjectContext ctx, Options opts, String layer, String mainClass, Support.Evaluation ev) {
        ProjectConfig cfg = ctx.cfg;
        File publish = ctx.publishDir;

        // full sync of compiled output into isolated publish dir
        syncPublishFull(ctx);

        File mainClassFile = new File(publish, mainClass.replace('.', '/') + ".class");
        if (!mainClassFile.isFile()) {
            throw new StartFailure("main_class_not_in_publish",
                    "Main class not found in publish dir: " + mainClassFile.getAbsolutePath(), "");
        }

        ProjectContext.JavaInfo java = "L1".equals(layer) ? ctx.jbrJava() : ctx.standardRuntimeJava();
        if (java.exe == null) {
            throw new StartFailure("java_missing", "Java executable not found for layer " + layer, "");
        }
        String jbrHome = "";
        String hsaTarget = "";
        if ("L1".equals(layer)) {
            jbrHome = ctx.resolveJbrHome();
            if (jbrHome.isEmpty()) throw new StartFailure("jbr_missing", "JBR home not resolved", "");
            hsaTarget = new File(jbrHome, "lib/hotswap/hotswap-agent.jar").getAbsolutePath();
            File hsaTargetFile = new File(hsaTarget);
            File sourceHsa = new File(ctx.resolveHsaJar());
            if (!hsaTargetFile.isFile() || !Util.canonicalPath(hsaTargetFile).equals(Util.canonicalPath(sourceHsa))) {
                if (!sourceHsa.isFile()) throw new StartFailure("hsa_missing", "HotSwapAgent jar not found", "");
                try {
                    Util.writeBytes(hsaTargetFile, Util.readBytes(sourceHsa));
                } catch (IOException e) {
                    throw new StartFailure("hsa_install_failed", "Cannot install HSA jar to " + hsaTarget + ": " + e.getMessage(), "");
                }
            }
        }

        // clean previous logs and handshake
        ctx.appLog.delete();
        ctx.appErrLog.delete();
        ctx.hsaLog.delete();
        ctx.agentHandshakeFile.delete();

        List<String> jvmArgs = new ArrayList<String>();
        jvmArgs.addAll(cfg.jvmArgs);
        if ("L1".equals(layer)) {
            jvmArgs.add("-XX:+AllowEnhancedClassRedefinition");
            jvmArgs.add("-XX:HotswapAgent=fatjar");
            jvmArgs.add("-DautoHotswap=true");
            jvmArgs.add("-DLOGFILE=" + ctx.hsaLog.getAbsolutePath());
        } else if ("L2".equals(layer)) {
            File self = selfJar();
            if (self == null) throw new StartFailure("hotdev_jar_not_found",
                    "Cannot locate hotdev.jar for -javaagent (set HOTDEV_JAR)", "");
            String token = Util.sha256Hex((System.nanoTime() + "|" + Math.random() + "|" + System.getProperty("user.name", "")).getBytes(StandardCharsets.UTF_8)).substring(0, 32);
            Properties ap = new Properties();
            ap.setProperty("token", token);
            ap.setProperty("handshake", ctx.agentHandshakeFile.getAbsolutePath());
            ap.setProperty("root.0", Util.canonicalPath(publish));
            ap.setProperty("structural", "reject");
            try {
                FileOutputStream fo = new FileOutputStream(ctx.agentConfigFile);
                try { ap.store(fo, "hotdev agent config"); } finally { fo.close(); }
            } catch (IOException e) {
                throw new StartFailure("agent_config_failed", "Cannot write agent config: " + e.getMessage(), "");
            }
            jvmArgs.add("-javaagent:" + self.getAbsolutePath() + "=config=" + ctx.agentConfigFile.getAbsolutePath());
        }

        List<String> cmd = new ArrayList<String>();
        cmd.add(java.exe);
        cmd.addAll(jvmArgs);
        cmd.add("-cp");
        cmd.add(ctx.runtimeClasspath(publish.getAbsolutePath()));
        cmd.add(mainClass);
        cmd.addAll(programArgs(ctx));

        // Windows CreateProcess 命令行上限约 32767 字符，classpath 过长时改用 JDK 9+ 的 @argfile 传参
        int cmdLength = 0;
        for (String a : cmd) {
            cmdLength += a.length() + 1;
        }
        if (Util.WINDOWS && java.major >= 9 && cmdLength > 30000) {
            try {
                File launchArgsFile = new File(ctx.stateDir, "launch-args.txt");
                StringBuilder argText = new StringBuilder();
                for (String a : cmd.subList(1, cmd.size())) {
                    argText.append(quoteArgFileArg(a)).append('\n');
                }
                Util.writeText(launchArgsFile, argText.toString());
                cmd = new ArrayList<String>();
                cmd.add(java.exe);
                cmd.add("@" + launchArgsFile.getAbsolutePath());
            } catch (IOException e) {
                throw new StartFailure("argfile_write_failed", "Cannot write launch argfile: " + e.getMessage(), "");
            }
        }

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(cfg.moduleDir);
        pb.redirectOutput(ctx.appLog);
        pb.redirectError(ctx.appErrLog);
        Map<String, String> env = pb.environment();
        for (Map.Entry<String, String> e : cfg.env.entrySet()) {
            if (e.getValue() == null) env.remove(e.getKey());
            else env.put(e.getKey(), e.getValue());
        }
        if (!cfg.springProfiles.isEmpty()) env.put("SPRING_PROFILES_ACTIVE", join(cfg.springProfiles, ","));

        long launchAt = System.currentTimeMillis();
        Process proc;
        try {
            proc = pb.start();
        } catch (IOException e) {
            throw new StartFailure("process_launch_failed", "Cannot launch JVM: " + e.getMessage(), "");
        }
        long pid = pidOf(proc);
        String pidStart = pid > 0 ? ProcessManager.startTime(pid) : "";
        List<String> layerWarnings = new ArrayList<String>();

        try {
            Ready ready = waitReady(ctx, proc, mainClassFile, layerWarnings, launchAt);
            if (!ready.ok) {
                throw new StartFailure(ready.reason, ready.detail, tailLogs(ctx, 3000));
            }

            Map<String, Object> canary = null;
            if ("L1".equals(layer)) {
                canary = l1Canary(ctx, mainClass, mainClassFile);
                if (!Boolean.TRUE.equals(canary.get("ok"))) {
                    throw new StartFailure(String.valueOf(canary.get("reason")),
                            "L1 canary failed: " + canary.get("detail"), tailLogs(ctx, 3000));
                }
            } else if ("L2".equals(layer)) {
                Map<String, Object> agent = l2AgentCheck(ctx);
                if (!Boolean.TRUE.equals(agent.get("ok"))) {
                    throw new StartFailure("agent_not_ready", String.valueOf(agent.get("detail")), tailLogs(ctx, 3000));
                }
                canary = Json.map("ok", true, "evidence", "agent_status_ok", "detail", agent.get("detail"));
            }

            // success: build + save session
            Map<String, Object> sessionData = new LinkedHashMap<String, Object>();
            sessionData.put("version", "1.0");
            sessionData.put("projectRoot", cfg.projectRoot.getAbsolutePath());
            sessionData.put("module", cfg.moduleRel);
            sessionData.put("moduleDir", cfg.moduleDir.getAbsolutePath());
            sessionData.put("layer", layer);
            sessionData.put("pid", pid);
            sessionData.put("pidStart", pidStart);
            sessionData.put("port", ready.port);
            sessionData.put("contextPath", ready.contextPath);
            sessionData.put("baseUrl", ready.baseUrl());
            sessionData.put("mainClass", mainClass);
            sessionData.put("publishDir", publish.getAbsolutePath());
            sessionData.put("buildTool", ctx.detectBuildTool());
            sessionData.put("bootVersion", ctx.springBootVersion == null ? "" : ctx.springBootVersion);
            sessionData.put("javaExe", java.exe);
            sessionData.put("javaHome", java.home == null ? "" : java.home);
            sessionData.put("jbrHome", jbrHome);
            sessionData.put("hsaJar", "L1".equals(layer) ? hsaTarget : "");
            sessionData.put("healthUrl", cfg.healthUrl == null ? "" : cfg.healthUrl);
            sessionData.put("startedAt", System.currentTimeMillis());
            sessionData.put("readyMs", System.currentTimeMillis() - launchAt);
            sessionData.put("dirty", false);
            sessionData.put("warnings", layerWarnings);
            sessionData.put("canary", canary);
            sessionData.put("lastApply", null);
            Session session = new Session(ctx.sessionFile, sessionData);
            session.save();

            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", true);
            out.put("status", "started");
            out.put("layer", layer);
            out.put("supportLevel", ev.get(layer).supportLevel);
            out.put("pid", pid);
            out.put("port", ready.port);
            out.put("contextPath", ready.contextPath);
            out.put("baseUrl", ready.baseUrl());
            out.put("mainClass", mainClass);
            out.put("readyMs", System.currentTimeMillis() - launchAt);
            out.put("canary", canary);
            out.put("capabilities", ev.get(layer).capabilities);
            out.put("combo", ev.combo);
            out.put("layerWarnings", layerWarnings);
            out.put("notes", ready.notes);
            return out;
        } catch (StartFailure f) {
            killStarted(proc, pid, pidStart, readyPortGuess(ctx));
            throw f;
        } catch (Throwable t) {
            killStarted(proc, pid, pidStart, readyPortGuess(ctx));
            if (t instanceof HotdevException) throw (HotdevException) t;
            throw new StartFailure("start_internal_error", t.toString(), tailLogs(ctx, 3000));
        }
    }

    private static int readyPortGuess(ProjectContext ctx) {
        return ctx.port();
    }

    private static void killStarted(Process proc, long pid, String pidStart, int port) {
        try { proc.destroy(); } catch (Throwable ignored) {}
        if (pid > 0 && ProcessManager.aliveWithStart(pid, pidStart)) {
            ProcessManager.killTree(pid, false);
            if (!ProcessManager.waitExit(pid, 2000)) {
                ProcessManager.killTree(pid, true);
                ProcessManager.waitExit(pid, 3000);
            }
        }
        if (port > 0) ProcessManager.waitPortClosed("127.0.0.1", port, 3000);
    }

    /** 把单个参数转成 JDK @argfile 的一行：统一用正斜杠避免反斜杠转义歧义，并加双引号容纳空格。 */
    private static String quoteArgFileArg(String arg) {
        return "\"" + arg.replace('\\', '/').replace("\"", "\\\"") + "\"";
    }

    private static List<String> programArgs(ProjectContext ctx) {
        ProjectConfig cfg = ctx.cfg;
        List<String> args = new ArrayList<String>(cfg.programArgs);
        if (!cfg.springProfiles.isEmpty() && !hasPrefix(args, "--spring.profiles.active")) {
            args.add("--spring.profiles.active=" + join(cfg.springProfiles, ","));
        }
        int port = ctx.port();
        if (port > 0 && !hasPrefix(args, "--server.port")) {
            args.add("--server.port=" + port);
        }
        return args;
    }

    private static boolean hasPrefix(List<String> l, String p) {
        for (String s : l) if (s != null && s.startsWith(p)) return true;
        return false;
    }

    private static final class Ready {
        boolean ok;
        String reason = "";
        String detail = "";
        int port;
        String contextPath = "";
        List<String> notes = new ArrayList<String>();

        String baseUrl() {
            if (port <= 0) return "";
            String cp = contextPath == null ? "" : contextPath;
            if (!cp.isEmpty() && !cp.startsWith("/")) cp = "/" + cp;
            if ("/".equals(cp)) cp = "";
            return "http://127.0.0.1:" + port + cp;
        }
    }

    private static final Pattern BOOT_READY = Pattern.compile(
            "(?m)(Started [^\\r\\n]+ in [\\d.]+ seconds|Tomcat started on port|Netty started on port|Started [^\\r\\n]+ in \\d+ milliseconds)");
    private static final Pattern LOG_PORT = Pattern.compile("(?i)started on port(?:\\(s\\))?:?\\s+(\\d+)");
    private static final Pattern LOG_CONTEXT = Pattern.compile("with context path '([^']*)'");

    private static Ready waitReady(ProjectContext ctx, Process proc, File mainClassFile, List<String> warnings, long launchAt) {
        ProjectConfig cfg = ctx.cfg;
        Ready r = new Ready();
        long timeoutMs = Math.max(5, cfg.startTimeoutSec) * 1000L;
        long deadline = launchAt + timeoutMs;
        Pattern custom = null;
        if (cfg.readyPattern != null && !cfg.readyPattern.isEmpty()) {
            try { custom = Pattern.compile(cfg.readyPattern); }
            catch (Exception e) { throw new StartFailure("bad_ready_pattern", "Invalid readyPattern: " + e.getMessage(), ""); }
        }
        boolean springApp = ctx.springBootMajor > 0 || isSpringBootClass(mainClassFile);
        int port = ctx.port();
        String ctxPath = ctx.contextPath() == null ? "" : ctx.contextPath();

        boolean ready = false;
        String evidence = "";
        while (System.currentTimeMillis() < deadline) {
            if (!proc.isAlive()) {
                r.ok = false;
                r.reason = "process_exited_before_ready";
                r.detail = "Process exited during startup (exit=" + safeExit(proc) + ")";
                return r;
            }
            String log = readAll(ctx.appLog);
            if (custom != null) {
                if (custom.matcher(log).find()) {
                    ready = true;
                    evidence = "readyPattern";
                }
            } else if (springApp) {
                if (BOOT_READY.matcher(log).find()) {
                    ready = true;
                    evidence = "spring_boot_ready";
                }
            } else {
                long elapsed = System.currentTimeMillis() - launchAt;
                if (port > 0 && ProcessManager.portOpen("127.0.0.1", port, 200)) {
                    ready = true;
                    evidence = "port_open";
                } else if (port <= 0 && elapsed >= 1500) {
                    ready = true;
                    evidence = "plain_process_alive";
                    warnings.add("readiness_assumed_no_web_signal");
                }
            }
            if (ready) {
                Matcher pm = LOG_PORT.matcher(log);
                int parsedPort = -1;
                while (pm.find()) {
                    try { parsedPort = Integer.parseInt(pm.group(1)); } catch (NumberFormatException ignored) {}
                }
                if (parsedPort > 0) port = parsedPort;
                Matcher cm = LOG_CONTEXT.matcher(log);
                String parsedCtx = null;
                while (cm.find()) parsedCtx = cm.group(1);
                if (parsedCtx != null && (cfg.contextPath == null || cfg.contextPath.isEmpty())) ctxPath = parsedCtx;
                break;
            }
            Util.sleep(200);
        }
        if (!ready) {
            r.ok = false;
            r.reason = "start_timeout";
            r.detail = "Application did not become ready within " + (timeoutMs / 1000) + "s";
            return r;
        }
        if (port > 0 && springApp && !ProcessManager.waitPortOpen("127.0.0.1", port, 15000)) {
            r.ok = false;
            r.reason = "port_not_open";
            r.detail = "Ready marker seen but port " + port + " did not open";
            return r;
        }
        if (ctxPath == null) ctxPath = "";
        if ("/".equals(ctxPath)) ctxPath = "";
        if (!ctxPath.isEmpty() && !ctxPath.startsWith("/")) ctxPath = "/" + ctxPath;
        r.ok = true;
        r.port = port;
        r.contextPath = ctxPath;
        r.notes.add("readyEvidence=" + evidence);
        return r;
    }

    private static boolean isSpringBootClass(File classFile) {
        try {
            ClassFile cf = ClassFile.parse(Util.readBytes(classFile));
            return cf.hasSpringBootApplication;
        } catch (Exception e) {
            return false;
        }
    }

    private static int safeExit(Process p) {
        try { return p.exitValue(); } catch (Exception e) { return -1; }
    }

    private static Map<String, Object> l1Canary(ProjectContext ctx, String mainClass, File mainClassFile) {
        String log = readAll(ctx.appLog);
        boolean loaded = log.contains("Loading Hotswap agent") || log.contains("Starting HotswapAgent");
        if (!loaded) {
            String hsa = readAll(ctx.hsaLog);
            loaded = hsa.contains("Loading Hotswap agent") || hsa.contains("Starting HotswapAgent");
        }
        if (!loaded) {
            return Json.map("ok", false, "reason", "hsa_not_loaded",
                    "detail", "HotSwapAgent startup log not found in app.log/hotswap-agent.log");
        }
        long hsaOff = Util.fileLength(ctx.hsaLog);
        long appOff = Util.fileLength(ctx.appLog);
        long t0 = System.currentTimeMillis();
        long now = System.currentTimeMillis();
        if (!mainClassFile.setLastModified(now)) {
            // try touch by rewriting identical bytes
            try { Util.writeBytes(mainClassFile, Util.readBytes(mainClassFile)); } catch (IOException ignored) {}
        }
        Pattern reload = Pattern.compile("Reloading classes \\[([^\\]]*)\\] \\(autoHotswap\\)");
        Pattern fail = Pattern.compile("Fail to reload classes \\[([^\\]]*)\\] \\(autoHotswap\\), msg is ([^\\r\\n]+)");
        long deadline = t0 + 8000;
        Util.sleep(100);
        while (System.currentTimeMillis() < deadline) {
            String nh = Util.readFileFrom(ctx.hsaLog, hsaOff);
            String na = Util.readFileFrom(ctx.appLog, appOff);
            String combined = nh + "\n" + na;
            Matcher fm = fail.matcher(combined);
            while (fm.find()) {
                return Json.map("ok", false, "reason", "canary_reload_failed",
                        "detail", "HSA failed to reload main class: " + fm.group(2),
                        "ms", System.currentTimeMillis() - t0);
            }
            Matcher rm = reload.matcher(combined);
            while (rm.find()) {
                for (String n : rm.group(1).split(",\\s*")) {
                    if (n.trim().equals(mainClass)) {
                        return Json.map("ok", true, "evidence", "hsa_autoHotswap_reloading",
                                "class", mainClass, "ms", System.currentTimeMillis() - t0,
                                "detail", "Reloading classes [" + mainClass + "] (autoHotswap)");
                    }
                }
            }
            Util.sleep(50);
        }
        return Json.map("ok", false, "reason", "canary_timeout",
                "detail", "No Reloading evidence for " + mainClass + " within 8s after touch",
                "ms", System.currentTimeMillis() - t0);
    }

    private static Map<String, Object> l2AgentCheck(ProjectContext ctx) {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (ctx.agentHandshakeFile.isFile()) {
                try {
                    String st = AgentClient.status(ctx.agentHandshakeFile);
                    if (st.startsWith("OK")) return Json.map("ok", true, "detail", st);
                } catch (Exception ignored) {}
            }
            Util.sleep(100);
        }
        return Json.map("ok", false, "detail", "Agent handshake/socket not ready: " + ctx.agentHandshakeFile);
    }

    // ------------------------------------------------------------------ publish sync

    private static Map<String, File> snapshotRoots(ProjectContext ctx) {
        Map<String, File> map = new LinkedHashMap<String, File>();
        for (String root : ctx.classRoots()) {
            File dir = new File(root);
            if (!dir.isDirectory()) continue;
            for (File f : Util.listFilesRecursive(dir)) {
                String rel = Util.relative(dir, f);
                if (!map.containsKey(rel)) map.put(rel, f);
            }
        }
        return map;
    }

    private static Map<String, File> snapshotDir(File dir) {
        Map<String, File> map = new LinkedHashMap<String, File>();
        if (!dir.isDirectory()) return map;
        for (File f : Util.listFilesRecursive(dir)) {
            map.put(Util.relative(dir, f), f);
        }
        return map;
    }

    private static final class SyncResult {
        final List<String> added = new ArrayList<String>();
        final List<String> modified = new ArrayList<String>();
        final List<String> deleted = new ArrayList<String>();
        boolean changed() { return !added.isEmpty() || !modified.isEmpty() || !deleted.isEmpty(); }
    }

    private static void syncPublishFull(ProjectContext ctx) {
        Map<String, File> target = snapshotRoots(ctx);
        Util.deleteRecursive(ctx.publishDir);
        if (!ctx.publishDir.mkdirs()) {
            throw new HotdevException(5, "Cannot create publish dir " + ctx.publishDir);
        }
        for (Map.Entry<String, File> e : target.entrySet()) {
            File dst = new File(ctx.publishDir, e.getKey());
            try {
                Util.writeBytes(dst, Util.readBytes(e.getValue()));
            } catch (IOException ex) {
                throw new HotdevException(5, "Cannot publish " + e.getKey() + ": " + ex.getMessage());
            }
        }
    }

    private static SyncResult syncPublishDelta(ProjectContext ctx) {
        Map<String, File> target = snapshotRoots(ctx);
        Map<String, File> publish = snapshotDir(ctx.publishDir);
        SyncResult sr = new SyncResult();
        for (Map.Entry<String, File> e : target.entrySet()) {
            String rel = e.getKey();
            File cur = publish.get(rel);
            try {
                if (cur == null) {
                    sr.added.add(rel);
                    Util.writeBytes(new File(ctx.publishDir, rel), Util.readBytes(e.getValue()));
                } else if (!Util.fileSha(cur).equals(Util.fileSha(e.getValue()))) {
                    sr.modified.add(rel);
                    Util.writeBytes(cur, Util.readBytes(e.getValue()));
                }
            } catch (IOException ex) {
                throw new HotdevException(5, "Cannot publish " + rel + ": " + ex.getMessage());
            }
        }
        for (Map.Entry<String, File> e : publish.entrySet()) {
            String rel = e.getKey();
            if (!target.containsKey(rel)) {
                sr.deleted.add(rel);
                e.getValue().delete();
            }
        }
        return sr;
    }

    // ------------------------------------------------------------------ apply

    private static Outcome apply(ProjectContext ctx, Options opts) {
        ctx.ensureStateDir();
        try (Session.Lock ignored = Session.Lock.acquire(ctx.lockFile)) {
            Session s = Session.load(ctx.sessionFile);
            if (!s.exists()) {
                throw new HotdevException(3, "No active session; use 'hotdev start' first",
                        Json.map("status", "not_running", "nextAction", "hotdev start"));
            }
            long pid = s.lng("pid", 0);
            if (!ProcessManager.aliveWithStart(pid, s.str("pidStart", ""))) {
                throw new HotdevException(3, "Session process is not running (pid " + pid + ")",
                        Json.map("status", "not_running", "pid", pid, "nextAction", "hotdev start"));
            }
            String layer = s.str("layer", "L3");
            boolean autoRestart = opts.bool("auto-restart") || ctx.cfg.autoRestartOnUnsupported;

            if (s.bool("dirty", false) && !opts.bool("force")) {
                if (autoRestart) {
                    Map<String, Object> restarted = restartProcess(ctx, opts, s, false, layer);
                    Map<String, Object> out = new LinkedHashMap<String, Object>();
                    out.put("ok", true);
                    out.put("status", "applied");
                    out.put("confirmation", "restart_performed");
                    out.put("originalStatus", "dirty_session");
                    out.put("layer", layer);
                    out.put("pid", restarted.get("pid"));
                    out.put("port", restarted.get("port"));
                    out.put("baseUrl", restarted.get("baseUrl"));
                    out.put("nextAction", "verify_behavior");
                    out.put("exitCode", 0);
                    s = Session.load(ctx.sessionFile);
                    if (s.exists()) {
                        s.put("dirty", false);
                        s.put("lastApply", Json.map("at", System.currentTimeMillis(),
                                "status", "applied", "category", "restart_performed"));
                        s.save();
                    }
                    return new Outcome(out, 0, null);
                } else {
                    Map<String, Object> out = new LinkedHashMap<String, Object>();
                    out.put("ok", false);
                    out.put("status", "restart_required");
                    out.put("category", "dirty_session");
                    out.put("reason", "previous apply left the session dirty (partial/rejected/unsupported)");
                    out.put("nextAction", "hotdev restart");
                    out.put("exitCode", 4);
                    return new Outcome(out, 4, null);
                }
            }

            ProjectContext.BuildResult build = ctx.build(false);
            if (!build.ok) {
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("ok", false);
                out.put("status", "compile_error");
                out.put("reason", build.reason);
                out.put("exitCode", build.exit);
                out.put("buildCommand", build.command);
                out.put("buildOutput", build.output);
                out.put("publishUntouched", true);
                out.put("nextAction", "fix compile errors and run apply again");
                return new Outcome(out, 3, null);
            }
            ctx.detectStatic();
            ctx.mainClass();

            // compute file diff (publish baseline vs new target)
            Map<String, File> target = snapshotRoots(ctx);
            Map<String, File> publish = snapshotDir(ctx.publishDir);
            List<String> added = new ArrayList<String>();
            List<String> modified = new ArrayList<String>();
            List<String> deleted = new ArrayList<String>();
            for (Map.Entry<String, File> e : target.entrySet()) {
                File cur = publish.get(e.getKey());
                if (cur == null) added.add(e.getKey());
                else if (!Util.fileSha(cur).equals(Util.fileSha(e.getValue()))) modified.add(e.getKey());
            }
            for (String rel : publish.keySet()) {
                if (!target.containsKey(rel)) deleted.add(rel);
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("layer", layer);
            out.put("added", added);
            out.put("modified", modified);
            out.put("deleted", deleted);
            if (added.isEmpty() && modified.isEmpty() && deleted.isEmpty()) {
                out.put("ok", true);
                out.put("status", "no_changes");
                out.put("nextAction", "none");
                return new Outcome(out, 0, null);
            }

            boolean nonClassChange = false;
            List<String> changedClasses = new ArrayList<String>();
            for (String rel : added) {
                if (rel.endsWith(".class")) changedClasses.add(rel.substring(0, rel.length() - 6).replace('/', '.'));
                else nonClassChange = true;
            }
            for (String rel : modified) {
                if (rel.endsWith(".class")) changedClasses.add(rel.substring(0, rel.length() - 6).replace('/', '.'));
                else nonClassChange = true;
            }
            for (String rel : deleted) {
                if (!rel.endsWith(".class")) nonClassChange = true;
            }

            // Per-layer structural prechecks must run against the pre-sync publish bytes.
            Map<String, Object> l2Precheck = null;
            Map<String, Object> l1Precheck = null;
            if (deleted.isEmpty() && !nonClassChange) {
                if ("L2".equals(layer)) l2Precheck = classifyL2(target, publish, added, modified);
                else if ("L1".equals(layer)) l1Precheck = classifyL1(target, publish, modified);
            }

            // Persist the new bytes into publish for all layers (restart will need them).
            SyncResult sr = syncPublishDelta(ctx);
            out.put("newClassCount", sr.added.size());
            out.put("modifiedClassCount", sr.modified.size());
            out.put("deletedCount", sr.deleted.size());
            out.put("changedClasses", changedClasses);

            Map<String, Object> applyResult;
            if ("L3".equals(layer)) {
                applyResult = restartRequired(out, "layer_restart_only",
                        "Session uses L3 (restart-only layer)");
            } else if (!deleted.isEmpty()) {
                applyResult = restartRequired(out, "delete_or_rename",
                        "Deleted class/resource is not hot-removable");
            } else if (nonClassChange) {
                applyResult = restartRequired(out, "resource_change",
                        "Resource/config file change requires restart");
            } else if ("L1".equals(layer) && l1Precheck != null && !Boolean.TRUE.equals(l1Precheck.get("compatible"))) {
                out.put("incompatible", l1Precheck.get("incompatible"));
                String category = String.valueOf(l1Precheck.get("category"));
                applyResult = restartRequired(out, category,
                        "Change cannot be applied by L1 hot swap (" + l1Precheck.get("summary") + ")");
            } else if ("L1".equals(layer)) {
                applyResult = applyL1(ctx, s, out, changedClasses, added, modified);
            } else if (l2Precheck != null && !Boolean.TRUE.equals(l2Precheck.get("compatible"))) {
                out.put("incompatible", l2Precheck.get("incompatible"));
                String category = String.valueOf(l2Precheck.get("category"));
                applyResult = restartRequired(out, category,
                        "Change is outside L2 method-body-only capability (" + l2Precheck.get("summary") + ")");
            } else {
                applyResult = applyL2Run(ctx, s, out, changedClasses);
            }

            int exit = ((Integer) applyResult.get("exitCode"));
            String status = String.valueOf(applyResult.get("status"));
            boolean dirty = "restart_required".equals(status) || "partial".equals(status) || "rejected".equals(status);
            if (dirty && autoRestart) {
                String originalStatus = status;
                String originalCategory = String.valueOf(applyResult.get("category"));
                try {
                    Map<String, Object> restarted = restartProcess(ctx, opts, s, false, layer);
                    applyResult.put("restartPerformed", true);
                    applyResult.put("originalStatus", originalStatus);
                    applyResult.put("originalCategory", originalCategory);
                    applyResult.put("ok", true);
                    applyResult.put("status", "applied");
                    applyResult.put("confirmation", "restart_performed");
                    applyResult.put("nextAction", "verify_behavior");
                    applyResult.put("pid", restarted.get("pid"));
                    applyResult.put("baseUrl", restarted.get("baseUrl"));
                    applyResult.put("port", restarted.get("port"));
                    applyResult.remove("exitCode");
                    dirty = false;
                    exit = 0;
                } catch (HotdevException e) {
                    applyResult.put("restartPerformed", false);
                    applyResult.put("restartError", e.getMessage());
                }
            }
            applyResult.put("exitCode", exit);
            s = Session.load(ctx.sessionFile);
            if (s.exists()) {
                s.put("dirty", dirty);
                Map<String, Object> summary = new LinkedHashMap<String, Object>();
                summary.put("at", System.currentTimeMillis());
                summary.put("status", applyResult.get("status"));
                summary.put("category", applyResult.get("category"));
                summary.put("confirmations", applyResult.get("confirmations"));
                summary.put("reason", applyResult.get("reason"));
                s.put("lastApply", summary);
                s.save();
            }
            return new Outcome(applyResult, exit, null);
        }
    }

    private static Map<String, Object> restartRequired(Map<String, Object> out, String category, String reason) {
        out.put("ok", false);
        out.put("status", "restart_required");
        out.put("category", category);
        out.put("restartReason", reason);
        out.put("reason", reason);
        out.put("nextAction", "hotdev restart");
        out.put("exitCode", 4);
        return out;
    }

    private static Map<String, Object> applyL1(ProjectContext ctx, Session s, Map<String, Object> out,
                                               List<String> changedClasses, List<String> added, List<String> modified) {
        long hsaOff = Util.fileLength(ctx.hsaLog);
        long appOff = Util.fileLength(ctx.appLog);
        // Files were already synced by caller.
        long start = System.currentTimeMillis();
        long deadline = start + Math.max(1500, ctx.cfg.reloadTimeoutMs);
        long firstEvidence = 0;
        Set<String> reloaded = new LinkedHashSet<String>();
        Set<String> beans = new LinkedHashSet<String>();
        List<String> errors = new ArrayList<String>();
        List<String> failClasses = new ArrayList<String>();
        String failMsg = "";
        Pattern reloadPat = Pattern.compile("Reloading classes \\[([^\\]]*)\\] \\(autoHotswap\\)");
        Pattern beanPat = Pattern.compile("add new spring bean '([^']+)'");
        Pattern failPat = Pattern.compile("Fail to reload classes \\[([^\\]]*)\\] \\(autoHotswap\\), msg is ([^\\r\\n]+)");
        Pattern failPat2 = Pattern.compile("ERROR[^\\r\\n]*Fail to reload classes \\[([^\\]]*)\\][^\\r\\n]*?(: [^\\r\\n]+)");

        while (System.currentTimeMillis() < deadline) {
            String nh = Util.readFileFrom(ctx.hsaLog, hsaOff);
            String na = Util.readFileFrom(ctx.appLog, appOff);
            String combined = nh + "\n" + na;
            // recompute (cheap; logs are small deltas)
            Set<String> rSet = new LinkedHashSet<String>();
            Matcher rm = reloadPat.matcher(combined);
            while (rm.find()) {
                for (String n : rm.group(1).split(",\\s*")) if (!n.trim().isEmpty()) rSet.add(n.trim());
            }
            Set<String> bSet = new LinkedHashSet<String>();
            Matcher bm = beanPat.matcher(combined);
            while (bm.find()) bSet.add(bm.group(1));
            List<String> errs = new ArrayList<String>();
            List<String> fcs = new ArrayList<String>();
            String fmsg = "";
            Matcher fm = failPat.matcher(combined);
            while (fm.find()) {
                errs.add("Fail to reload classes [" + fm.group(1) + "]: " + fm.group(2));
                fcs.add(fm.group(1));
                fmsg = fm.group(2);
            }
            if (errs.isEmpty()) {
                Matcher fm2 = failPat2.matcher(combined);
                while (fm2.find()) {
                    errs.add("Fail to reload classes [" + fm2.group(1) + "]: " + fm2.group(2));
                    fcs.add(fm2.group(1));
                    fmsg = fm2.group(2);
                }
            }
            reloaded = rSet;
            beans = bSet;
            errors = errs;
            failClasses = fcs;
            failMsg = fmsg;
            if (!errors.isEmpty()) {
                Util.sleep(150);
                break;
            }
            if (!reloaded.isEmpty() || !beans.isEmpty()) {
                if (firstEvidence == 0) firstEvidence = System.currentTimeMillis();
                if (System.currentTimeMillis() >= firstEvidence + ctx.cfg.springReloadDelayMs + 300) break;
            }
            Util.sleep(120);
        }
        long elapsed = System.currentTimeMillis() - start;
        out.put("elapsedMs", elapsed);
        // hsaLog and appLog both carry the same HSA lines; dedupe
        errors = new ArrayList<String>(new LinkedHashSet<String>(errors));
        failClasses = new ArrayList<String>(new LinkedHashSet<String>(failClasses));
        List<String> confirmations = new ArrayList<String>();
        if (!errors.isEmpty()) {
            out.put("failures", errors);
            out.put("failedClasses", failClasses);
            String category = failMsg.contains("superclass or interfaces") ? "hierarchy_change" : "unsupported_structural_change";
            Map<String, Object> res = restartRequired(out, category, "JVM/HotSwapAgent rejected redefinition: " + failMsg);
            res.put("confirmations", confirmations);
            res.put("rejectedClasses", failClasses);
            return res;
        }
        if (!reloaded.isEmpty()) {
            out.put("reloadedClasses", new ArrayList<String>(reloaded));
            confirmations.add("hsa_autoHotswap_reloading");
            if (beans.isEmpty()) out.put("reloadEvidence", "Reloading classes " + reloaded);
        }
        if (!beans.isEmpty()) {
            out.put("newBeans", new ArrayList<String>(beans));
            confirmations.add("hsa_new_spring_bean");
        }
        boolean observed = !reloaded.isEmpty() || !beans.isEmpty();
        if (!observed) {
            out.put("notes", "No HSA reload/bean evidence observed within timeout; changed classes may not have been loaded yet. Verify behavior before trusting.");
            confirmations.add("hsa_canary_active");
            out.put("reloadEvidence", "none_observed");
        } else {
            // check modified existing classes (ignoring added ones) all observed when they were loaded
            List<String> missing = new ArrayList<String>();
            for (String mod : modified) {
                if (!mod.endsWith(".class")) continue;
                String cn = mod.substring(0, mod.length() - 6).replace('/', '.');
                if (!reloaded.contains(cn)) missing.add(cn);
            }
            if (!missing.isEmpty()) {
                out.put("notReloadedClasses", missing);
                out.put("notes", "Some modified classes were not listed in HSA Reloading (likely not loaded yet). Verify behavior.");
            }
        }
        out.put("ok", true);
        out.put("status", "triggered");
        out.put("confirmation", "hsa_trigger_only");
        out.put("confirmations", confirmations);
        out.put("nextAction", "verify_behavior");
        out.put("exitCode", 0);
        out.put("verified", false);
        return out;
    }

    /** L1 precheck: JBR supports structure/annotation changes, but not hierarchy, class modifiers, or <clinit> semantics. */
    private static Map<String, Object> classifyL1(Map<String, File> target, Map<String, File> publish,
                                                  List<String> modified) {
        Map<String, Object> res = new LinkedHashMap<String, Object>();
        List<Map<String, Object>> incompatible = new ArrayList<Map<String, Object>>();
        String worstCategory = "none";
        for (String rel : modified) {
            if (!rel.endsWith(".class")) continue;
            String cn = rel.substring(0, rel.length() - 6).replace('/', '.');
            File oldF = publish.get(rel);
            File newF = target.get(rel);
            ClassDiff.Diff d;
            try {
                d = ClassDiff.compare(Util.readBytes(oldF), Util.readBytes(newF));
            } catch (IOException e) {
                incompatible.add(Json.map("class", cn, "category", "parse_error",
                        "reasons", new ArrayList<String>(java.util.Arrays.asList(e.toString()))));
                if ("none".equals(worstCategory)) worstCategory = "parse_error";
                continue;
            }
            List<String> blocked = new ArrayList<String>();
            String cat = null;
            for (String r : d.reasons) {
                if (r.startsWith("class name changed") || r.startsWith("superclass changed") || r.startsWith("interfaces changed")) {
                    blocked.add(r);
                    cat = "hierarchy_change";
                    break;
                }
            }
            if (blocked.isEmpty()) {
                for (String r : d.reasons) {
                    if (r.startsWith("class modifiers changed")) {
                        blocked.add(r);
                        cat = "structural_change";
                        break;
                    }
                }
            }
            if (blocked.isEmpty()) {
                for (String r : d.reasons) {
                    if (r.startsWith("static initializer changed") || r.contains("<clinit>")) {
                        blocked.add(r);
                        cat = "static_initializer_change";
                        break;
                    }
                }
            }
            if (!blocked.isEmpty()) {
                incompatible.add(Json.map("class", cn, "category", cat, "reasons", blocked));
                if ("none".equals(worstCategory)) worstCategory = cat;
            }
        }
        res.put("compatible", incompatible.isEmpty());
        res.put("incompatible", incompatible);
        res.put("category", worstCategory);
        res.put("summary", incompatible.size() + " change(s) require restart");
        return res;
    }

    /** L2 precheck: every changed class must be a modified existing class with method-body-only diff. */
    private static Map<String, Object> classifyL2(Map<String, File> target, Map<String, File> publish,
                                                  List<String> added, List<String> modified) {
        Map<String, Object> res = new LinkedHashMap<String, Object>();
        List<Map<String, Object>> incompatible = new ArrayList<Map<String, Object>>();
        String worstCategory = "none";
        for (String rel : added) {
            if (!rel.endsWith(".class")) continue;
            incompatible.add(Json.map("class", rel.substring(0, rel.length() - 6).replace('/', '.'),
                    "category", "structural_change", "reasons", new ArrayList<String>(java.util.Arrays.asList("class added (L2 cannot register new classes)"))));
            worstCategory = "structural_change";
        }
        for (String rel : modified) {
            if (!rel.endsWith(".class")) continue;
            String cn = rel.substring(0, rel.length() - 6).replace('/', '.');
            File oldF = publish.get(rel);
            File newF = target.get(rel);
            ClassDiff.Diff d;
            try {
                d = ClassDiff.compare(Util.readBytes(oldF), Util.readBytes(newF));
            } catch (IOException e) {
                incompatible.add(Json.map("class", cn, "category", "parse_error",
                        "reasons", new ArrayList<String>(java.util.Arrays.asList(e.toString()))));
                worstCategory = "parse_error";
                continue;
            }
            if (!d.compatible) {
                List<String> reasons = new ArrayList<String>(d.reasons);
                incompatible.add(Json.map("class", cn, "category", d.category, "reasons", reasons));
                if ("none".equals(worstCategory)) worstCategory = d.category;
            }
        }
        res.put("compatible", incompatible.isEmpty());
        res.put("incompatible", incompatible);
        res.put("category", worstCategory);
        res.put("summary", incompatible.size() + " incompatible class(es)");
        return res;
    }

    private static Map<String, Object> applyL2Run(ProjectContext ctx, Session s, Map<String, Object> out, List<String> changedClasses) {
        AgentClient.ApplyOutcome[] outcomes;
        List<AgentClient.ApplyOutcome> list;
        try {
            list = AgentClient.apply(ctx.agentHandshakeFile, 0, changedClasses);
        } catch (HotdevException e) {
            Map<String, Object> res = new LinkedHashMap<String, Object>(out);
            res.put("ok", false);
            res.put("status", "session_error");
            res.put("reason", e.getMessage());
            res.put("nextAction", "hotdev restart");
            res.put("exitCode", e.exitCode == 0 ? 5 : e.exitCode);
            return res;
        }
        List<String> applied = new ArrayList<String>();
        List<String> notLoaded = new ArrayList<String>();
        List<Map<String, Object>> problems = new ArrayList<Map<String, Object>>();
        boolean anyRejected = false;
        boolean anyRestart = false;
        List<Map<String, Object>> details = new ArrayList<Map<String, Object>>();
        for (AgentClient.ApplyOutcome o : list) {
            details.add(AgentClient.outcomeMap(o));
            if ("ok".equals(o.kind)) applied.add(o.className);
            else if ("not_loaded".equals(o.kind)) notLoaded.add(o.className);
            else {
                problems.add(AgentClient.outcomeMap(o));
                if ("rejected".equals(o.kind)) anyRejected = true;
                if ("restart_required".equals(o.kind) || "error".equals(o.kind) || "rejected".equals(o.kind)) anyRestart = true;
            }
        }
        out.put("details", details);
        out.put("appliedClasses", applied);
        if (!notLoaded.isEmpty()) out.put("notLoadedClasses", notLoaded);
        List<String> confirmations = new ArrayList<String>();
        if (!applied.isEmpty()) confirmations.add("redefineClasses_ok");

        if (!problems.isEmpty()) {
            out.put("problems", problems);
            boolean allRestart = !anyRejected;
            String status = allRestart && applied.isEmpty() ? "restart_required" : (applied.isEmpty() ? "rejected" : "partial");
            out.put("ok", false);
            out.put("status", status);
            out.put("category", anyRejected ? "jvm_rejected" : "structural_change");
            out.put("reason", "Agent could not apply all changed classes");
            out.put("confirmations", confirmations);
            out.put("nextAction", "hotdev restart");
            out.put("exitCode", 4);
            return out;
        }
        if (!applied.isEmpty()) {
            out.put("ok", true);
            out.put("status", "applied");
            out.put("confirmation", "redefineClasses_ok");
            out.put("confirmations", confirmations);
            out.put("nextAction", notLoaded.isEmpty() ? "verify_behavior" : "verify_behavior (not-loaded classes will use new bytes on first load)");
            out.put("exitCode", 0);
            return out;
        }
        // only not_loaded classes
        out.put("ok", true);
        out.put("status", "triggered");
        out.put("confirmation", "bytes_published_not_loaded");
        out.put("confirmations", confirmations);
        out.put("notes", "Changed classes are not loaded yet; the new bytes are in publish and will be used on first load.");
        out.put("nextAction", "verify_behavior");
        out.put("exitCode", 0);
        return out;
    }

    // ------------------------------------------------------------------ status / logs / verify

    private static Outcome status(ProjectContext ctx, Options opts) {
        Session s = Session.load(ctx.sessionFile);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        if (!s.exists()) {
            out.put("ok", true);
            out.put("status", "not_started");
            out.put("running", false);
            return new Outcome(out, 0, null);
        }
        long pid = s.lng("pid", 0);
        boolean alive = pid > 0 && ProcessManager.aliveWithStart(pid, s.str("pidStart", ""));
        out.put("ok", true);
        out.put("status", alive ? "running" : "stale");
        out.put("running", alive);
        out.put("stale", !alive);
        out.put("layer", s.str("layer", ""));
        out.put("pid", pid);
        out.put("port", s.integer("port", 0));
        out.put("contextPath", s.str("contextPath", ""));
        out.put("baseUrl", s.str("baseUrl", ""));
        out.put("mainClass", s.str("mainClass", ""));
        out.put("bootVersion", s.str("bootVersion", ""));
        out.put("dirty", s.bool("dirty", false));
        out.put("startedAt", s.lng("startedAt", 0));
        out.put("lastApply", s.data.get("lastApply"));
        out.put("canary", s.data.get("canary"));
        out.put("warnings", s.data.get("warnings"));
        out.put("fallbacks", s.data.get("fallbacks"));
        if (alive && "L2".equals(s.str("layer", ""))) {
            try { out.put("agentStatus", AgentClient.status(ctx.agentHandshakeFile)); }
            catch (Exception e) { out.put("agentStatus", "ERR " + e.getMessage()); }
        }
        return new Outcome(out, 0, null);
    }

    private static Outcome logs(ProjectContext ctx, Options opts) {
        int lines = opts.intValue("lines", 100);
        File f;
        if (opts.bool("err")) f = ctx.appErrLog;
        else if (opts.bool("agent")) {
            f = ctx.hsaLog.isFile() ? ctx.hsaLog : ctx.appLog;
        } else f = ctx.appLog;
        if (opts.bool("stream")) {
            long off = opts.has("from-start") ? 0 : Util.fileLength(f);
            Session s = Session.load(ctx.sessionFile);
            long pid = s.lng("pid", 0);
            while (true) {
                String chunk = Util.readFileFrom(f, off);
                if (!chunk.isEmpty()) {
                    System.out.print(chunk);
                    System.out.flush();
                    off += chunk.getBytes(StandardCharsets.UTF_8).length;
                }
                if (pid > 0 && !ProcessManager.aliveWithStart(pid, s.str("pidStart", ""))) break;
                if (pid <= 0) break;
                Util.sleep(250);
            }
            return new Outcome(null, 0, "");
        }
        if (!f.isFile()) return new Outcome(null, 0, "");
        String all;
        try {
            all = readAll(f);
        } catch (Exception e) {
            return new Outcome(null, 0, "");
        }
        List<String> ls = Util.splitLines(all);
        if (lines <= 0) lines = ls.size();
        int from = Math.max(0, ls.size() - lines);
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < ls.size(); i++) {
            sb.append(ls.get(i)).append('\n');
        }
        return new Outcome(null, 0, sb.toString());
    }

    private static Outcome verify(ProjectContext ctx, Options opts) {
        Session s = Session.load(ctx.sessionFile);
        List<Map<String, Object>> checks = new ArrayList<Map<String, Object>>();
        if (!s.exists()) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", false);
            out.put("status", "not_running");
            out.put("checks", checks);
            return new Outcome(out, 3, null);
        }
        long pid = s.lng("pid", 0);
        boolean alive = pid > 0 && ProcessManager.aliveWithStart(pid, s.str("pidStart", ""));
        checks.add(Json.map("name", "process", "ok", alive, "detail", "pid=" + pid));
        int port = s.integer("port", 0);
        if (port > 0) {
            boolean open = ProcessManager.portOpen("127.0.0.1", port, 1500);
            checks.add(Json.map("name", "port", "ok", open, "detail", "127.0.0.1:" + port));
        }
        String layer = s.str("layer", "");
        if ("L2".equals(layer) && alive) {
            try {
                String st = AgentClient.status(ctx.agentHandshakeFile);
                checks.add(Json.map("name", "agent", "ok", st.startsWith("OK"), "detail", st));
            } catch (Exception e) {
                checks.add(Json.map("name", "agent", "ok", false, "detail", e.getMessage()));
            }
        } else if ("L1".equals(layer)) {
            String alog = readAll(ctx.appLog);
            String hlog = readAll(ctx.hsaLog);
            boolean ok = alog.contains("Loading Hotswap agent") || alog.contains("Starting HotswapAgent")
                    || hlog.contains("Loading Hotswap agent") || hlog.contains("Starting HotswapAgent");
            checks.add(Json.map("name", "agent", "ok", ok, "detail", "HotSwapAgent startup marker"));
        }
        String healthUrl = s.str("healthUrl", "");
        if (healthUrl != null && !healthUrl.isEmpty()) {
            ProcessManager.HttpResult hr = ProcessManager.httpGet(healthUrl, 5000);
            boolean ok = hr.code >= 200 && hr.code < 400;
            checks.add(Json.map("name", "health", "ok", ok, "detail", "url=" + healthUrl + " code=" + hr.code
                    + (hr.error == null ? "" : " error=" + hr.error)));
        }
        String url = opts.get("url", null);
        String expect = opts.get("expect", null);
        if (url != null && !url.isEmpty()) {
            ProcessManager.HttpResult hr = ProcessManager.httpGet(url, 8000);
            boolean ok = hr.code >= 200 && hr.code < 400;
            if (ok && expect != null && !hr.body.contains(expect)) ok = false;
            Map<String, Object> ch = Json.map("name", "http", "ok", ok, "detail", "url=" + url + " code=" + hr.code
                    + " body=" + Util.truncate(hr.body, 200));
            checks.add(ch);
        }
        boolean allOk = true;
        for (Map<String, Object> c : checks) if (!Boolean.TRUE.equals(c.get("ok"))) allOk = false;
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", allOk);
        out.put("status", allOk ? "verified" : "verify_failed");
        out.put("layer", layer);
        out.put("pid", pid);
        out.put("baseUrl", s.str("baseUrl", ""));
        out.put("checks", checks);
        return new Outcome(out, allOk ? 0 : 3, null);
    }

    // ------------------------------------------------------------------ setup

    private static Outcome setup(ProjectConfig cfg, Options opts) {
        File home = Util.hotdevHome().toFile();
        ProjectContext ctx = new ProjectContext(cfg);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        boolean didInstall = false;

        String jbrInstall = null;
        String hsaInstall = null;

        if (opts.has("hsa-jar")) {
            File src = new File(opts.get("hsa-jar", ""));
            if (!src.isFile()) throw new HotdevException(2, "HSA jar not found: " + src);
            String ver = jarVersion(src);
            if (ver.isEmpty()) ver = "unknown";
            File dir = new File(home, "tools/hsa/" + ver);
            if (!dir.mkdirs() && !dir.isDirectory()) throw new HotdevException(5, "Cannot create " + dir);
            File dst = new File(dir, "hotswap-agent.jar");
            try {
                Util.writeBytes(dst, Util.readBytes(src));
            } catch (IOException e) {
                throw new HotdevException(5, "Cannot install HSA jar: " + e.getMessage());
            }
            hsaInstall = dst.getAbsolutePath();
            didInstall = true;
            out.put("installedHsa", Json.map("path", hsaInstall, "version", ver, "sha256", Util.fileSha(dst)));
        }

        if (opts.has("jbr-home")) {
            File srcHome = new File(opts.get("jbr-home", ""));
            ProjectContext.JavaInfo ji = ctx.inspectJava(srcHome);
            if (ji.exe == null) throw new HotdevException(2, "Not a Java home (bin/java missing): " + srcHome);
            if (!ji.isJbr) throw new HotdevException(2, "Not a JetBrains Runtime (JBR): " + srcHome);
            if (!ji.enhancedRedefinition) throw new HotdevException(2, "JBR does not support -XX:+AllowEnhancedClassRedefinition: " + srcHome);
            if (ji.major < 17) throw new HotdevException(2, "JBR major version " + ji.major + " < 17 is not supported");
            File targetDir = new File(home, "tools/jbr/" + ji.major);
            if (!targetDir.mkdirs() && !targetDir.isDirectory()) throw new HotdevException(5, "Cannot create " + targetDir);
            String canonSrc = Util.canonicalPath(srcHome);
            String canonTarget = Util.canonicalPath(targetDir);
            if (!canonSrc.equals(canonTarget)) {
                try {
                    Util.writeText(new File(targetDir, "path.txt"), canonSrc + "\n");
                } catch (IOException e) {
                    throw new HotdevException(5, "Cannot write pointer: " + e.getMessage());
                }
            }
            jbrInstall = canonSrc;
            didInstall = true;
            out.put("installedJbr", Json.map("major", ji.major, "version", ji.version, "home", canonSrc, "pointer", targetDir.getAbsolutePath()));
            // if an HSA jar is available, make sure JBR's fatjar slot exists
            File slot = new File(canonSrc, "lib/hotswap/hotswap-agent.jar");
            File sourceHsa = new File(ctx.resolveHsaJar());
            if (!slot.isFile() && sourceHsa.isFile()) {
                try {
                    Util.writeBytes(slot, Util.readBytes(sourceHsa));
                    out.put("installedHsaToJbr", slot.getAbsolutePath());
                } catch (IOException e) {
                    out.put("warnHsaToJbr", "cannot copy HSA jar to " + slot + ": " + e.getMessage());
                }
            }
        }

        // report current installs
        List<Map<String, Object>> jbrList = new ArrayList<Map<String, Object>>();
        File jbrRoot = new File(home, "tools/jbr");
        File[] jbrKids = jbrRoot.listFiles();
        if (jbrKids != null) {
            for (File d : jbrKids) {
                if (!d.isDirectory()) continue;
                File ptr = new File(d, "path.txt");
                String target = d.getAbsolutePath();
                if (ptr.isFile()) {
                    try { target = Util.readText(ptr).trim(); } catch (IOException ignored) {}
                }
                ProjectContext.JavaInfo ji = ctx.inspectJava(new File(target));
                jbrList.add(Json.map("major", d.getName(), "home", target, "exists", ji.exe != null,
                        "version", ji.version, "isJbr", ji.isJbr, "enhanced", ji.enhancedRedefinition));
            }
        }
        List<Map<String, Object>> hsaList = new ArrayList<Map<String, Object>>();
        File hsaRoot = new File(home, "tools/hsa");
        File[] hsaKids = hsaRoot.listFiles();
        if (hsaKids != null) {
            for (File d : hsaKids) {
                File jar = new File(d, "hotswap-agent.jar");
                if (jar.isFile()) {
                    hsaList.add(Json.map("version", d.getName(), "path", jar.getAbsolutePath(),
                            "sha256", Util.fileSha(jar)));
                }
            }
        }
        out.put("ok", true);
        out.put("status", didInstall ? "installed" : "setup");
        out.put("hotdevHome", home.getAbsolutePath());
        out.put("tools", Json.map("jbr", jbrList, "hsa", hsaList));
        out.put("usage", "hotdev setup --jbr-home <JBR dir> [--hsa-jar <hotswap-agent.jar>]");
        return new Outcome(out, 0, null);
    }

    private static String jarVersion(File jar) {
        try {
            java.util.jar.JarFile jf = new java.util.jar.JarFile(jar);
            try {
                java.util.jar.Manifest mf = jf.getManifest();
                if (mf != null) {
                    String v = mf.getMainAttributes().getValue("Implementation-Version");
                    if (v != null && !v.trim().isEmpty()) return v.trim();
                }
            } finally { jf.close(); }
        } catch (Exception ignored) {}
        Matcher m = Pattern.compile("(\\d+\\.\\d+\\.\\d+)").matcher(jar.getName());
        return m.find() ? m.group(1) : "";
    }

    // ------------------------------------------------------------------ helpers

    private static File selfJar() {
        try {
            File f = new File(Hotdev.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (f.isFile() && f.getName().endsWith(".jar")) return f;
        } catch (Exception ignored) {}
        String env = Util.env("HOTDEV_JAR");
        if (env != null && new File(env).isFile()) return new File(env);
        return null;
    }

    private static long pidOf(Process p) {
        try {
            Method m = Process.class.getMethod("pid");
            Object v = m.invoke(p);
            if (v instanceof Number) return ((Number) v).longValue();
        } catch (Throwable ignored) {}
        // Java 8 fallback (Windows ProcessImpl holds a long handle that equals the OS pid)
        try {
            Field f = p.getClass().getDeclaredField("handle");
            f.setAccessible(true);
            Object v = f.get(p);
            if (v instanceof Number) return ((Number) v).longValue();
        } catch (Throwable ignored) {}
        try {
            Field f = p.getClass().getDeclaredField("pid");
            f.setAccessible(true);
            Object v = f.get(p);
            if (v instanceof Number) return ((Number) v).longValue();
        } catch (Throwable ignored) {}
        return -1;
    }

    private static String readAll(File f) {
        try {
            if (f == null || !f.isFile()) return "";
            long len = f.length();
            if (len > 4 * 1024 * 1024) {
                byte[] all = Util.readBytes(f);
                return new String(all, all.length - 4 * 1024 * 1024, 4 * 1024 * 1024, StandardCharsets.UTF_8);
            }
            return Util.readText(f);
        } catch (IOException e) {
            return "";
        }
    }

    private static String tailLogs(ProjectContext ctx, int maxChars) {
        StringBuilder sb = new StringBuilder();
        String app = readAll(ctx.appLog);
        String err = readAll(ctx.appErrLog);
        if (!app.isEmpty()) sb.append("--- app.log ---\n").append(app);
        if (!err.isEmpty()) sb.append("\n--- app.err.log ---\n").append(err);
        String s = sb.toString();
        if (s.length() > maxChars) s = s.substring(s.length() - maxChars);
        return s;
    }

    private static String join(List<String> l, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < l.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(l.get(i));
        }
        return sb.toString();
    }
}
