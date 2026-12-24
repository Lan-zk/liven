package com.liven;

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
public final class Liven {
    private Liven() {}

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
            if (!opts.bool("verbose")) slimDoctor(report);
            return new Outcome(report, Boolean.TRUE.equals(report.get("ok")) ? 0 : 2, null);
        }
        if ("config".equals(command)) return new Outcome(configInfo(cfg), 0, null);
        if ("init".equals(command)) return init(new ProjectContext(cfg), opts);
        if ("setup".equals(command)) {
            return setup(cfg, opts);
        }
        ProjectContext ctx = new ProjectContext(cfg);
        if ("start".equals(command)) return maybeSlimStart(start(ctx, opts), opts);
        if ("up".equals(command)) return maybeSlimStart(up(ctx, opts), opts);
        if ("__start-worker".equals(command)) return startWorker(ctx, opts);
        if ("apply".equals(command)) return apply(ctx, opts);
        if ("restart".equals(command)) return maybeSlimStart(restart(ctx, opts), opts);
        if ("stop".equals(command)) return stop(ctx, opts);
        if ("status".equals(command)) return status(ctx, opts);
        if ("logs".equals(command)) return logs(ctx, opts);
        if ("verify".equals(command)) return verify(ctx, opts);
        if ("watch".equals(command)) return watch(ctx, opts);
        throw new LivenException(2, "Unknown command: " + command);
    }

    // ------------------------------------------------------------------ start / stop / restart

    private static Outcome start(ProjectContext ctx, Options opts) {
        ctx.ensureStateDir();
        Session existing = Session.load(ctx.sessionFile);
        if (existing.exists()) {
            long pid = existing.lng("pid", 0);
            if (pid > 0 && ProcessManager.aliveWithStart(pid, existing.str("pidStart", ""))) {
                Map<String, Object> extra = Json.map(
                        "status", "already_running",
                        "pid", pid,
                        "layer", existing.str("layer", ""),
                        "baseUrl", existing.str("baseUrl", ""),
                        "nextAction", "use up (reuse), apply, restart, or stop");
                throw new LivenException(2, "liven session already running (pid " + pid + ")", extra);
            }
        }
        Map<String, Object> starting = activeStartProgress(ctx);
        if (starting != null && !opts.bool("internal-worker")) {
            throw new LivenException(2, "liven session is already starting (worker pid " + starting.get("workerPid") + ")",
                    Json.map("status", "already_starting", "workerPid", starting.get("workerPid"),
                            "phase", starting.get("phase"), "progressFile", ctx.progressFile.getAbsolutePath(),
                            "nextAction", "liven status --wait (or liven up to attach/reuse)"));
        }
        if (isDetached(opts)) return detachedStart(ctx, opts);
        return startSync(ctx, opts);
    }

    private static Outcome up(ProjectContext ctx, Options opts) {
        ctx.ensureStateDir();
        Session existing = Session.load(ctx.sessionFile);
        if (existing.exists()) {
            long pid = existing.lng("pid", 0);
            if (pid > 0 && ProcessManager.aliveWithStart(pid, existing.str("pidStart", ""))) {
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("ok", true);
                out.put("status", "running");
                out.put("reused", true);
                out.put("layer", existing.str("layer", ""));
                out.put("pid", pid);
                out.put("port", existing.integer("port", 0));
                out.put("baseUrl", existing.str("baseUrl", ""));
                out.put("contextPath", existing.str("contextPath", ""));
                out.put("mainClass", existing.str("mainClass", ""));
                out.put("dirty", existing.bool("dirty", false));
                out.put("startedAt", existing.lng("startedAt", 0));
                out.put("nextAction", "apply");
                return new Outcome(out, 0, null);
            }
        }
        Map<String, Object> starting = activeStartProgress(ctx);
        if (starting != null) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", true);
            out.put("status", "starting");
            out.put("reused", true);
            out.put("pid", starting.get("workerPid"));
            out.put("phase", starting.get("phase"));
            out.put("detail", starting.get("detail"));
            out.put("elapsedMs", starting.get("elapsedMs"));
            out.put("progressFile", ctx.progressFile.getAbsolutePath());
            out.put("nextAction", "liven status --wait");
            return new Outcome(out, 0, null);
        }
        if (isDetached(opts)) return detachedStart(ctx, opts);
        return startSync(ctx, opts);
    }

    private static boolean isDetached(Options opts) {
        return opts.bool("detach") || opts.bool("no-wait");
    }

    /** Returns live detached-start progress (status=starting and worker process still alive), else null. */
    private static Map<String, Object> activeStartProgress(ProjectContext ctx) {
        Map<String, Object> prog = readProgress(ctx);
        if (prog == null || !"starting".equals(prog.get("status"))) return null;
        long workerPid = prog.get("workerPid") instanceof Number ? ((Number) prog.get("workerPid")).longValue() : 0;
        if (workerPid > 0 && ProcessManager.isAlive(workerPid)) return prog;
        return null;
    }

    private static Outcome startSync(ProjectContext ctx, Options opts) {
        ctx.ensureStateDir();
        progressWrite(ctx, "starting", "preparing", "acquiring lock", null);
        try {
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
                                "nextAction", "use up (reuse), restart/stop, or apply for incremental changes");
                        throw new LivenException(2, "liven session already running (pid " + pid + ")", extra);
                    }
                    ctx.sessionFile.delete();
                }
                ctx.detectStatic();
                Map<String, Object> result = startInternal(ctx, opts, null, true);
                progressWrite(ctx, "done", "started", "", Json.map(
                        "pid", result.get("pid"), "layer", result.get("layer"),
                        "port", result.get("port"), "baseUrl", result.get("baseUrl")));
                return new Outcome(result, 0, null);
            }
        } catch (LivenException e) {
            Map<String, Object> ex = new LinkedHashMap<String, Object>(e.extra);
            progressWrite(ctx, "failed",
                    e.extra.get("status") == null ? "error" : String.valueOf(e.extra.get("status")),
                    e.getMessage(), ex);
            throw e;
        } catch (RuntimeException e) {
            progressWrite(ctx, "failed", "internal_error", e.toString(), null);
            throw e;
        }
    }

    private static Outcome startWorker(ProjectContext ctx, Options opts) {
        ctx.ensureStateDir();
        try {
            Outcome o = startSync(ctx, opts);
            return o;
        } catch (LivenException e) {
            Map<String, Object> ex = new LinkedHashMap<String, Object>(e.extra);
            progressWrite(ctx, "failed",
                    e.extra.get("status") == null ? "error" : String.valueOf(e.extra.get("status")),
                    e.getMessage(), ex);
            throw e;
        } catch (Throwable t) {
            progressWrite(ctx, "failed", "internal_error", t.toString(), null);
            if (t instanceof RuntimeException) throw (RuntimeException) t;
            throw new RuntimeException(t);
        }
    }

    private static Outcome detachedStart(ProjectContext ctx, Options opts) {
        File jar = selfJar();
        if (jar == null) {
            throw new LivenException(2, "Cannot locate liven.jar for detach (set LIVEN_JAR)");
        }
        String javaExe = new File(System.getProperty("java.home", ""), "bin/" + (Util.WINDOWS ? "java.exe" : "java")).getAbsolutePath();
        List<String> cmd = new ArrayList<String>();
        cmd.add(javaExe);
        cmd.add("-jar");
        cmd.add(jar.getAbsolutePath());
        cmd.add("__start-worker");
        boolean skippedCommand = false;
        for (String a : opts.rawArgs) {
            if (!skippedCommand && !a.startsWith("--")) { skippedCommand = true; continue; }
            if ("--detach".equals(a) || "--no-wait".equals(a) || "--internal-worker".equals(a)) continue;
            cmd.add(a);
        }
        cmd.add("--project");
        cmd.add(ctx.cfg.projectRoot.getAbsolutePath());
        cmd.add("--internal-worker");
        ctx.ensureStateDir();
        File workerLog = new File(ctx.stateDir, "worker.log");
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(ctx.cfg.projectRoot);
        pb.redirectErrorStream(true);
        pb.redirectOutput(workerLog);
        progressWrite(ctx, "starting", "spawning", "spawning worker", null);
        try {
            Process p = pb.start();
            long wpid = pidOf(p);
            progressAttachWorker(ctx, wpid);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", true);
            out.put("status", "starting");
            out.put("detached", true);
            out.put("pid", wpid);
            out.put("progressFile", ctx.progressFile.getAbsolutePath());
            out.put("workerLog", workerLog.getAbsolutePath());
            out.put("nextAction", "liven status --wait");
            return new Outcome(out, 0, null);
        } catch (IOException e) {
            throw new LivenException(5, "Cannot spawn detached worker: " + e.getMessage());
        }
    }

    /** Record worker pid without clobbering progress already advanced/completed by a fast worker. */
    private static void progressAttachWorker(ProjectContext ctx, long workerPid) {
        try {
            Map<String, Object> cur = readProgress(ctx);
            if (cur == null) {
                progressWrite(ctx, "starting", "spawned", "worker pid=" + workerPid, Json.map("workerPid", workerPid));
                return;
            }
            if (!"starting".equals(cur.get("status"))) return;
            Map<String, Object> p = new LinkedHashMap<String, Object>(cur);
            p.put("workerPid", workerPid);
            long now = System.currentTimeMillis();
            long startedAt = cur.get("startedAt") instanceof Number ? ((Number) cur.get("startedAt")).longValue() : now;
            p.put("startedAt", startedAt);
            p.put("updatedAt", now);
            p.put("elapsedMs", Math.max(0, now - startedAt));
            if ("spawning".equals(cur.get("phase")) || cur.get("phase") == null) {
                p.put("phase", "spawned");
                p.put("detail", "worker pid=" + workerPid);
            }
            Util.writeTextAtomic(ctx.progressFile, Json.stringify(p));
        } catch (Exception ignored) {}
    }

    private static void progressWrite(ProjectContext ctx, String status, String phase, String detail, Map<String, Object> extra) {
        try {
            ctx.ensureStateDir();
            Map<String, Object> p = new LinkedHashMap<String, Object>();
            long now = System.currentTimeMillis();
            long startedAt = now;
            if (ctx.progressFile.isFile()) {
                try {
                    Map<String, Object> old = Json.asMap(Json.parse(Util.readText(ctx.progressFile)));
                    if (old != null && "starting".equals(old.get("status"))
                            && old.get("startedAt") instanceof Number) {
                        startedAt = ((Number) old.get("startedAt")).longValue();
                    }
                    if (old != null && "starting".equals(old.get("status"))) {
                        if (old.get("workerPid") != null) p.put("workerPid", old.get("workerPid"));
                        if (old.get("appPid") != null) p.put("appPid", old.get("appPid"));
                    }
                } catch (Exception ignored) {}
            }
            p.put("startedAt", startedAt);
            p.put("updatedAt", now);
            p.put("elapsedMs", Math.max(0, now - startedAt));
            if (extra != null) p.putAll(extra);
            // Reserved fields win over arbitrary exception extras (which may carry a status like compile_error).
            p.put("status", status);
            p.put("phase", phase);
            p.put("detail", detail == null ? "" : detail);
            Util.writeTextAtomic(ctx.progressFile, Json.stringify(p));
        } catch (Exception ignored) {}
    }

    private static void progressLog(ProjectContext ctx, String phase, String detail) {
        progressWrite(ctx, "starting", phase, detail, null);
        System.err.println("[liven] " + phase + (detail == null || detail.isEmpty() ? "" : ": " + detail));
        System.err.flush();
    }

    private static Map<String, Object> readProgress(ProjectContext ctx) {
        if (ctx.progressFile.isFile()) {
            try {
                Object o = Json.parse(Util.readText(ctx.progressFile));
                if (o instanceof Map) return Json.asMap(o);
            } catch (Exception ignored) {}
        }
        return null;
    }

    private static Outcome stop(ProjectContext ctx, Options opts) {
        ctx.ensureStateDir();
        // 若正在 detached 启动中，worker 持有状态锁；先取消 worker/app，再走正常 stop。
        Map<String, Object> early = readProgress(ctx);
        if (early != null && "starting".equals(early.get("status"))) {
            long workerPid = early.get("workerPid") instanceof Number ? ((Number) early.get("workerPid")).longValue() : 0;
            long appPid = early.get("appPid") instanceof Number ? ((Number) early.get("appPid")).longValue() : 0;
            if (workerPid > 0 && ProcessManager.isAlive(workerPid)) {
                ProcessManager.killTree(workerPid, false);
                if (!ProcessManager.waitExit(workerPid, 2000)) {
                    ProcessManager.killTree(workerPid, true);
                    ProcessManager.waitExit(workerPid, 2000);
                }
            }
            if (appPid > 0 && ProcessManager.isAlive(appPid)) {
                ProcessManager.killTree(appPid, false);
                if (!ProcessManager.waitExit(appPid, 2000)) {
                    ProcessManager.killTree(appPid, true);
                    ProcessManager.waitExit(appPid, 2000);
                }
            }
            Util.sleep(200);
        }
        try (Session.Lock ignored = Session.Lock.acquire(ctx.lockFile)) {
            Session s = Session.load(ctx.sessionFile);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            if (!s.exists()) {
                Map<String, Object> prog = readProgress(ctx);
                if (prog != null && "starting".equals(prog.get("status"))) {
                    long workerPid = prog.get("workerPid") instanceof Number ? ((Number) prog.get("workerPid")).longValue() : 0;
                    long appPid = prog.get("appPid") instanceof Number ? ((Number) prog.get("appPid")).longValue() : 0;
                    if (workerPid > 0 && ProcessManager.isAlive(workerPid)) {
                        ProcessManager.killTree(workerPid, false);
                        if (!ProcessManager.waitExit(workerPid, 2000)) {
                            ProcessManager.killTree(workerPid, true);
                            ProcessManager.waitExit(workerPid, 2000);
                        }
                    }
                    if (appPid > 0 && ProcessManager.isAlive(appPid)) {
                        ProcessManager.killTree(appPid, false);
                        if (!ProcessManager.waitExit(appPid, 2000)) {
                            ProcessManager.killTree(appPid, true);
                            ProcessManager.waitExit(appPid, 2000);
                        }
                    }
                    ctx.progressFile.delete();
                }
                // Clear stale progress records (done/failed/cancelled) so status reports not_started after stop.
                ctx.progressFile.delete();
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
                throw new LivenException(3, "No active session; use 'liven start' first",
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
        progressLog(ctx, "preparing", "detecting project");
        if (ctx.springBootVersion == null) ctx.detectStatic();

        ctx.detectStatic();
        int expectedPort = ctx.expectedPort();
        if (expectedPort > 0 && ProcessManager.portOpen("127.0.0.1", expectedPort, 250)) {
            Map<String, Object> owner = ProcessManager.portOwner(expectedPort);
            String next = "stop the process using port " + expectedPort + " or start liven with --port <other>";
            Map<String, Object> extra = Json.map(
                    "status", "port_in_use",
                    "port", expectedPort,
                    "occupant", owner,
                    "nextAction", next);
            throw new LivenException(2, "Port " + expectedPort + " is already in use"
                    + (owner == null ? "" : " (pid=" + owner.get("pid") + " name=" + owner.get("name") + ")"), extra);
        }

        ProjectContext.BuildResult build = null;
        if (buildFirst) {
            progressLog(ctx, "building", ctx.detectBuildTool() + " compile");
            build = ctx.build(true);
            if (!build.ok) {
                Map<String, Object> extra = Json.map(
                        "status", "compile_error",
                        "reason", build.reason,
                        "exitCode", build.exit,
                        "buildCommand", build.command,
                        "buildOutput", build.output,
                        "buildLog", build.logFile,
                        "nextAction", "fix compile errors, then run apply or start again");
                throw new LivenException(3, "Compile failed (" + build.reason + ")", extra);
            }
        } else {
            if (ctx.classpathEntries.isEmpty()) ctx.reloadClasspathFromFile();
            if (ctx.classpathEntries.isEmpty()) {
                build = ctx.build(true);
                if (!build.ok) {
                    throw new LivenException(3, "Classpath missing and compile failed (" + build.reason + ")",
                            Json.map("status", "compile_error", "reason", build.reason, "buildOutput", build.output));
                }
            }
        }
        ctx.detectStatic();
        String mainClass = ctx.mainClass();
        if (mainClass == null || mainClass.isEmpty()) {
            throw new LivenException(2, "Cannot determine main class; set mainClass in .liven.json or --main-class",
                    Json.map("status", "no_main_class"));
        }

        Support.Evaluation ev = Support.evaluate(ctx);
        List<String> candidates = new ArrayList<String>();
        boolean auto = forcedLayer == null && (cfg.layer == null || "auto".equalsIgnoreCase(cfg.layer));
        if (!auto) {
            String requested = forcedLayer != null ? forcedLayer : cfg.layer;
            requested = requested == null ? "" : requested.toUpperCase();
            if (!requested.equals("L1") && !requested.equals("L2") && !requested.equals("L3")) {
                throw new LivenException(2, "Unknown layer '" + requested + "' (expected L1, L2, L3, or auto)",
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
                throw new LivenException(2, "Layer " + requested + " is not available: blockers=" + le.blockers, extra);
            }
            candidates.add(requested);
        } else {
            if (ev.recommendedLayer != null && ev.get(ev.recommendedLayer).available) candidates.add(ev.recommendedLayer);
            for (String l : new String[]{"L1", "L2", "L3"}) {
                if (ev.get(l).available && !candidates.contains(l)) candidates.add(l);
            }
            if (candidates.isEmpty()) {
                throw new LivenException(2, "No available hot reload layer",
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
        throw new LivenException(3, "Failed to start application", extra);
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
        progressLog(ctx, "launching", "layer " + layer + ", publishing classes");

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
            if (self == null) throw new StartFailure("liven_jar_not_found",
                    "Cannot locate liven.jar for -javaagent (set LIVEN_JAR)", "");
            String token = Util.sha256Hex((System.nanoTime() + "|" + Math.random() + "|" + System.getProperty("user.name", "")).getBytes(StandardCharsets.UTF_8)).substring(0, 32);
            Properties ap = new Properties();
            ap.setProperty("token", token);
            ap.setProperty("handshake", ctx.agentHandshakeFile.getAbsolutePath());
            ap.setProperty("root.0", Util.canonicalPath(publish));
            ap.setProperty("structural", "reject");
            try {
                FileOutputStream fo = new FileOutputStream(ctx.agentConfigFile);
                try { ap.store(fo, "liven agent config"); } finally { fo.close(); }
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
        String pidStart = "";
        List<String> layerWarnings = new ArrayList<String>();
        progressWrite(ctx, "starting", "waiting_ready", "pid=" + pid + ", waiting for startup signal",
                Json.map("appPid", pid));
        System.err.println("[liven] waiting_ready: pid=" + pid + ", waiting for startup signal");
        System.err.flush();

        try {
            Ready ready = waitReady(ctx, proc, mainClassFile, layerWarnings, launchAt);
            if (!ready.ok) {
                throw new StartFailure(ready.reason, ready.detail, tailLogs(ctx, 3000));
            }

            Map<String, Object> canary = null;
            if ("L1".equals(layer)) {
                progressLog(ctx, "canary", "verifying HotSwapAgent auto-reload");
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

            // 部分运行时（如 WSL/Linux）在进程刚 spawn 时读到的启动时间与稳定后不同，保存会话前取稳定值。
            pidStart = pid > 0 ? ProcessManager.startTime(pid) : "";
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
            if (t instanceof LivenException) throw (LivenException) t;
            throw new StartFailure("start_internal_error", t.toString(), tailLogs(ctx, 3000));
        }
    }

    private static int readyPortGuess(ProjectContext ctx) {
        return ctx.port();
    }

    private static void killStarted(Process proc, long pid, String pidStart, int port) {
        try { proc.destroy(); } catch (Throwable ignored) {}
        if (pid > 0 && ProcessManager.isAlive(pid)) {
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
        String host = "127.0.0.1";
        String contextPath = "";
        List<String> notes = new ArrayList<String>();

        String baseUrl() {
            if (port <= 0) return "";
            String cp = contextPath == null ? "" : contextPath;
            if (!cp.isEmpty() && !cp.startsWith("/")) cp = "/" + cp;
            if ("/".equals(cp)) cp = "";
            return "http://" + host + ":" + port + cp;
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
        long nextReport = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (System.currentTimeMillis() >= nextReport) {
                long elapsed = (System.currentTimeMillis() - launchAt) / 1000;
                String last = lastLogLine(ctx);
                progressLog(ctx, "waiting_ready", "elapsed=" + elapsed + "s"
                        + (last.isEmpty() ? "" : ", last=" + Util.truncate(last, 160)));
                nextReport = System.currentTimeMillis() + 5000;
            }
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
        // 某些 Linux/WSL 上的 JVM 默认只监听 IPv6；选一个实际可达的回环主机作为 baseUrl。
        if (port > 0 && !ProcessManager.tcpConnect("127.0.0.1", port, 300)
                && ProcessManager.tcpConnect("::1", port, 300)) {
            r.host = "localhost";
        }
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
            throw new LivenException(5, "Cannot create publish dir " + ctx.publishDir);
        }
        for (Map.Entry<String, File> e : target.entrySet()) {
            File dst = new File(ctx.publishDir, e.getKey());
            try {
                Util.writeBytes(dst, Util.readBytes(e.getValue()));
            } catch (IOException ex) {
                throw new LivenException(5, "Cannot publish " + e.getKey() + ": " + ex.getMessage());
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
                throw new LivenException(5, "Cannot publish " + rel + ": " + ex.getMessage());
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
                throw new LivenException(3, "No active session; use 'liven start' first",
                        Json.map("status", "not_running", "nextAction", "liven start"));
            }
            long pid = s.lng("pid", 0);
            if (!ProcessManager.aliveWithStart(pid, s.str("pidStart", ""))) {
                throw new LivenException(3, "Session process is not running (pid " + pid + ")",
                        Json.map("status", "not_running", "pid", pid, "nextAction", "liven start"));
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
                    return finishApplyVerify(ctx, opts, out, 0);
                } else {
                    Map<String, Object> out = new LinkedHashMap<String, Object>();
                    out.put("ok", false);
                    out.put("status", "restart_required");
                    out.put("category", "dirty_session");
                    out.put("reason", "previous apply left the session dirty (partial/rejected/unsupported)");
                    out.put("nextAction", "liven restart");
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
                return finishApplyVerify(ctx, opts, out, 0);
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
                } catch (LivenException e) {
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
            return finishApplyVerify(ctx, opts, applyResult, exit);
        }
    }

    private static Map<String, Object> restartRequired(Map<String, Object> out, String category, String reason) {
        out.put("ok", false);
        out.put("status", "restart_required");
        out.put("category", category);
        out.put("restartReason", reason);
        out.put("reason", reason);
        out.put("nextAction", "liven restart");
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
        } catch (LivenException e) {
            Map<String, Object> res = new LinkedHashMap<String, Object>(out);
            res.put("ok", false);
            res.put("status", "session_error");
            res.put("reason", e.getMessage());
            res.put("nextAction", "liven restart");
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
            out.put("nextAction", "liven restart");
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
        boolean wait = opts.bool("wait");
        int timeoutSec = opts.intValue("timeout", 0);
        if (timeoutSec <= 0) timeoutSec = Math.max(30, ctx.cfg.startTimeoutSec + 15);
        long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
        while (true) {
            Map<String, Object> out = statusReport(ctx);
            if (!wait) return new Outcome(out, 0, null);
            String st = String.valueOf(out.get("status"));
            if (!"starting".equals(st)) {
                int exit = "start_failed".equals(st) ? 3 : 0;
                return new Outcome(out, exit, null);
            }
            if (System.currentTimeMillis() >= deadline) {
                out.put("waitTimedOut", true);
                return new Outcome(out, 0, null);
            }
            Util.sleep(500);
        }
    }

    private static Map<String, Object> statusReport(ProjectContext ctx) {
        Session s = Session.load(ctx.sessionFile);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        if (!s.exists()) {
            Map<String, Object> p = readProgress(ctx);
            if (p != null) {
                String ps = String.valueOf(p.get("status") == null ? "" : p.get("status"));
                long pstart = p.get("startedAt") instanceof Number ? ((Number) p.get("startedAt")).longValue() : 0;
                long elapsed = pstart > 0 ? System.currentTimeMillis() - pstart : 0;
                long wpid = p.get("workerPid") instanceof Number ? ((Number) p.get("workerPid")).longValue() : 0;
                if ("starting".equals(ps)) {
                    boolean alive = wpid <= 0 || ProcessManager.isAlive(wpid);
                    out.put("ok", true);
                    out.put("status", alive ? "starting" : "start_failed");
                    out.put("running", false);
                    out.put("phase", p.get("phase"));
                    out.put("detail", p.get("detail"));
                    out.put("elapsedMs", elapsed);
                    if (wpid > 0) out.put("workerPid", wpid);
                    out.put("progressFile", ctx.progressFile.getAbsolutePath());
                    out.put("workerLog", new File(ctx.stateDir, "worker.log").getAbsolutePath());
                    if (!alive) out.put("error", "start worker exited before publishing session; see workerLog");
                    return out;
                }
                if ("failed".equals(ps)) {
                    out.put("ok", false);
                    out.put("status", "start_failed");
                    out.put("running", false);
                    out.put("phase", p.get("phase"));
                    out.put("error", p.get("detail"));
                    out.put("elapsedMs", elapsed);
                    out.put("progressFile", ctx.progressFile.getAbsolutePath());
                    out.put("workerLog", new File(ctx.stateDir, "worker.log").getAbsolutePath());
                    return out;
                }
            }
            out.put("ok", true);
            out.put("status", "not_started");
            out.put("running", false);
            out.put("nextAction", "liven up");
            return out;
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
        Object warnings = s.data.get("warnings");
        if (warnings instanceof List && !((List<?>) warnings).isEmpty()) out.put("warnings", warnings);
        Object fallbacks = s.data.get("fallbacks");
        if (fallbacks instanceof List && !((List<?>) fallbacks).isEmpty()) out.put("fallbacks", fallbacks);
        if (alive && "L2".equals(s.str("layer", ""))) {
            try { out.put("agentStatus", AgentClient.status(ctx.agentHandshakeFile)); }
            catch (Exception e) { out.put("agentStatus", "ERR " + e.getMessage()); }
        }
        return out;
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
            String pidStart = s.str("pidStart", "");
            int deadChecks = 0;
            while (true) {
                String chunk = Util.readFileFrom(f, off);
                if (!chunk.isEmpty()) {
                    System.out.print(chunk);
                    System.out.flush();
                    off += chunk.getBytes(StandardCharsets.UTF_8).length;
                }
                if (pid <= 0) break;
                // Windows tasklist 探测可能偶发超时，连续多次确认进程不在才结束流
                if (ProcessManager.aliveWithStart(pid, pidStart)) {
                    deadChecks = 0;
                } else if (++deadChecks >= 3) {
                    break;
                }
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
        if (!s.exists()) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", false);
            out.put("status", "not_running");
            out.put("checks", new ArrayList<Object>());
            out.put("nextAction", "liven up");
            return new Outcome(out, 3, null);
        }
        Map<String, Object> vr = runVerify(ctx, s, opts);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", vr.get("ok"));
        out.put("status", Boolean.TRUE.equals(vr.get("ok")) ? "verified" : "verify_failed");
        out.put("layer", vr.get("layer"));
        out.put("pid", vr.get("pid"));
        out.put("baseUrl", vr.get("baseUrl"));
        out.put("checks", vr.get("checks"));
        Object w = vr.get("warnings");
        if (w instanceof List && !((List<?>) w).isEmpty()) out.put("warnings", w);
        return new Outcome(out, Boolean.TRUE.equals(vr.get("ok")) ? 0 : 3, null);
    }

    /** Shared verification checks: process, port, reload agent, health/url+expect, and project verifyCommand. */
    private static Map<String, Object> runVerify(ProjectContext ctx, Session s, Options opts) {
        ProjectConfig cfg = ctx.cfg;
        List<Map<String, Object>> checks = new ArrayList<Map<String, Object>>();
        List<String> warnings = new ArrayList<String>();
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
        if ((healthUrl == null || healthUrl.isEmpty()) && cfg.healthUrl != null && !cfg.healthUrl.isEmpty()) healthUrl = cfg.healthUrl;
        if (healthUrl != null && !healthUrl.isEmpty()) {
            ProcessManager.HttpResult hr = ProcessManager.httpGet(healthUrl, 5000);
            boolean ok = hr.code >= 200 && hr.code < 400;
            checks.add(Json.map("name", "health", "ok", ok, "detail", "url=" + healthUrl + " code=" + hr.code
                    + (hr.error == null ? "" : " error=" + hr.error)));
        }
        String url = opts.get("url", cfg.verifyUrl);
        String expect = opts.get("expect", cfg.verifyExpect);
        if (url != null && !url.isEmpty()) {
            ProcessManager.HttpResult hr = ProcessManager.httpGet(url, 8000);
            boolean ok = hr.code >= 200 && hr.code < 400;
            if (ok && expect != null && !expect.isEmpty() && !hr.body.contains(expect)) ok = false;
            Map<String, Object> ch = Json.map("name", "http", "ok", ok, "detail", "url=" + url + " code=" + hr.code
                    + " body=" + Util.truncate(hr.body, 300));
            if (expect != null && !expect.isEmpty()) ch.put("expect", expect);
            checks.add(ch);
        }
        List<String> verifyCmd = Util.commandTokens(cfg.verifyCommand);
        if (!verifyCmd.isEmpty()) {
            Map<String, String> env = new LinkedHashMap<String, String>();
            env.put("LIVEN_BASE_URL", s.str("baseUrl", ""));
            env.put("LIVEN_PORT", String.valueOf(port));
            env.put("LIVEN_PID", String.valueOf(pid));
            env.put("LIVEN_LAYER", layer);
            env.put("LIVEN_SESSION_FILE", ctx.sessionFile.getAbsolutePath());
            env.put("LIVEN_APP_LOG", ctx.appLog.getAbsolutePath());
            env.put("LIVEN_MODULE_DIR", cfg.moduleDir.getAbsolutePath());
            int timeoutSec = Math.max(1, cfg.verifyTimeoutSec);
            long t0 = System.currentTimeMillis();
            Util.CommandResult r = Util.runWithShellIfNeeded(verifyCmd, cfg.moduleDir, env, timeoutSec * 1000L);
            boolean ok = r.exit == 0 && r.finished;
            Map<String, Object> ch = Json.map("name", "command", "ok", ok,
                    "detail", "exit=" + r.exit + " ms=" + r.ms + " output=" + Util.truncate(r.output(), 500));
            ch.put("command", r.commandLine);
            checks.add(ch);
        }
        boolean behavior = (url != null && !url.isEmpty())
                || (healthUrl != null && !healthUrl.isEmpty())
                || !verifyCmd.isEmpty();
        if (!behavior) warnings.add("no_behavior_check_configured (set verifyUrl/verifyExpect or verifyCommand)");
        boolean allOk = true;
        for (Map<String, Object> c : checks) if (!Boolean.TRUE.equals(c.get("ok"))) allOk = false;
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", allOk);
        out.put("layer", layer);
        out.put("pid", pid);
        out.put("baseUrl", s.str("baseUrl", ""));
        out.put("checks", checks);
        if (!warnings.isEmpty()) out.put("warnings", warnings);
        return out;
    }

    private static Outcome finishApplyVerify(ProjectContext ctx, Options opts, Map<String, Object> applyResult, int exit) {
        if (!opts.bool("verify") || exit != 0) {
            return new Outcome(applyResult, exit, null);
        }
        Session vs = Session.load(ctx.sessionFile);
        Map<String, Object> vr = runVerify(ctx, vs, opts);
        applyResult.put("verification", vr);
        if (Boolean.TRUE.equals(vr.get("ok"))) {
            applyResult.put("verified", true);
            return new Outcome(applyResult, exit, null);
        }
        String prev = String.valueOf(applyResult.get("status"));
        applyResult.put("applyStatus", prev);
        applyResult.put("verified", false);
        applyResult.put("ok", false);
        applyResult.put("status", "verify_failed");
        applyResult.put("exitCode", 3);
        applyResult.put("nextAction", "inspect verification/logs, fix behavior, then run liven verify");
        return new Outcome(applyResult, 3, null);
    }

    /** Compact doctor output: keep decision-relevant fields; full details need --verbose. */
    @SuppressWarnings("unchecked")
    private static void slimDoctor(Map<String, Object> report) {
        Object comboObj = report.get("combo");
        if (comboObj instanceof Map) {
            Map<String, Object> combo = (Map<String, Object>) comboObj;
            Map<String, Object> slim = new LinkedHashMap<String, Object>();
            String[] keys = {"os", "buildTool", "projectJdkVersion", "projectJdkMajor", "jbrMajor",
                    "jbrVersion", "hsaVersion", "springBootVersion", "module", "mainClass"};
            for (String k : keys) if (combo.containsKey(k)) slim.put(k, combo.get(k));
            report.put("combo", slim);
        }
        Object layersObj = report.get("layers");
        if (layersObj instanceof Map) {
            Map<String, Object> layers = (Map<String, Object>) layersObj;
            for (Object v : layers.values()) {
                if (v instanceof Map) {
                    Map<String, Object> l = (Map<String, Object>) v;
                    l.remove("capabilities");
                    Object w = l.get("warnings");
                    if (w instanceof List && ((List<?>) w).isEmpty()) l.remove("warnings");
                }
            }
        }
        Object w = report.get("warnings");
        if (w instanceof List && ((List<?>) w).isEmpty()) report.remove("warnings");
    }

    private static Outcome maybeSlimStart(Outcome o, Options opts) {
        if (o.json != null && !opts.bool("verbose")) slimStart(o.json);
        return o;
    }

    /** Compact start/up/restart output; --verbose returns the full combo and capabilities. */
    @SuppressWarnings("unchecked")
    private static void slimStart(Map<String, Object> out) {
        out.remove("capabilities");
        Object comboObj = out.get("combo");
        if (comboObj instanceof Map) {
            Map<String, Object> combo = (Map<String, Object>) comboObj;
            Map<String, Object> slim = new LinkedHashMap<String, Object>();
            String[] keys = {"os", "buildTool", "projectJdkVersion", "projectJdkMajor", "jbrMajor",
                    "jbrVersion", "hsaVersion", "springBootVersion", "module", "mainClass"};
            for (String k : keys) if (combo.containsKey(k)) slim.put(k, combo.get(k));
            out.put("combo", slim);
        }
        for (String k : new String[]{"warnings", "layerWarnings", "fallbacks", "notes"}) {
            Object v = out.get(k);
            if (v instanceof List && ((List<?>) v).isEmpty()) out.remove(k);
        }
    }

    // ------------------------------------------------------------------ watch

    @SuppressWarnings("unchecked")
    private static Outcome watch(ProjectContext ctx, Options opts) {
        Session s = Session.load(ctx.sessionFile);
        if (!s.exists() || !ProcessManager.aliveWithStart(s.lng("pid", 0), s.str("pidStart", ""))) {
            throw new LivenException(3, "No running session to watch", Json.map(
                    "status", "not_running", "nextAction", "liven up"));
        }
        int interval = Math.max(100, opts.has("interval") ? opts.intValue("interval", 0)
                : (opts.has("watch-interval") ? ctx.cfg.watchIntervalMs : ctx.cfg.watchIntervalMs));
        int debounce = Math.max(0, opts.has("debounce") ? opts.intValue("debounce", 0)
                : ctx.cfg.watchDebounceMs);
        boolean once = opts.bool("once");
        int maxApplies = opts.intValue("max-applies", 0);
        List<String> roots = ctx.watchRoots();
        if (roots.isEmpty()) {
            throw new LivenException(2, "No watchable source roots found (set watchPaths in config)");
        }
        emitEvent(Json.map("event", "watch_started", "ok", true, "pid", s.lng("pid", 0),
                "layer", s.str("layer", ""), "intervalMs", interval, "debounceMs", debounce,
                "roots", roots, "files", watchSnapshot(roots).size()));
        Map<String, String> snap = watchSnapshot(roots);
        int applies = 0;
        while (true) {
            Session cur = Session.load(ctx.sessionFile);
            if (!cur.exists() || !ProcessManager.aliveWithStart(cur.lng("pid", 0), cur.str("pidStart", ""))) {
                emitEvent(Json.map("event", "watch_stopped", "ok", false, "reason", "session_stopped"));
                return new Outcome(null, 3, "");
            }
            Map<String, String> latest = watchSnapshot(roots);
            List<String> changed = diffSnapshots(snap, latest);
            if (!changed.isEmpty()) {
                // debounce: wait for the tree to settle so editors/build tools finish writing
                if (debounce > 0) {
                    Map<String, String> last = latest;
                    for (int i = 0; i < 40; i++) {
                        Util.sleep(debounce);
                        latest = watchSnapshot(roots);
                        if (latest.equals(last)) break;
                        last = latest;
                    }
                }
                changed = diffSnapshots(snap, latest);
                snap = latest;
                List<String> rel = new ArrayList<String>();
                for (String c : changed) rel.add(Util.relative(ctx.cfg.projectRoot, new File(c)));
                emitEvent(Json.map("event", "change", "count", rel.size(), "files", rel));
                Map<String, Object> res;
                int exit;
                try {
                    Outcome o = apply(ctx, opts);
                    res = o.json == null ? new LinkedHashMap<String, Object>() : o.json;
                    exit = o.exit;
                } catch (LivenException e) {
                    res = new LinkedHashMap<String, Object>(e.extra);
                    res.put("ok", false);
                    res.put("status", e.extra.get("status") == null ? "error" : e.extra.get("status"));
                    res.put("error", e.getMessage());
                    exit = e.exitCode;
                }
                applies++;
                Map<String, Object> ev = new LinkedHashMap<String, Object>();
                ev.put("event", "apply_result");
                ev.put("ok", res.get("ok"));
                ev.put("status", res.get("status"));
                ev.put("exitCode", exit);
                for (String k : new String[]{"layer", "confirmation", "category", "reason", "nextAction",
                        "added", "modified", "deleted", "changedClasses", "verification", "error"}) {
                    if (res.containsKey(k)) ev.put(k, res.get(k));
                }
                emitEvent(ev);
                if (once) return new Outcome(null, exit, "");
                if (maxApplies > 0 && applies >= maxApplies) return new Outcome(null, 0, "");
            }
            Util.sleep(interval);
        }
    }

    private static void emitEvent(Map<String, Object> ev) {
        System.out.println(Json.stringify(ev));
        System.out.flush();
    }

    private static Map<String, String> watchSnapshot(List<String> roots) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        for (String r : roots) {
            File f = new File(r);
            if (f.isFile()) {
                out.put(f.getAbsolutePath(), f.length() + ":" + f.lastModified());
            } else if (f.isDirectory()) {
                walkWatch(f, out, 0);
            }
        }
        return out;
    }

    private static void walkWatch(File dir, Map<String, String> out, int depth) {
        if (depth > 16) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        java.util.Arrays.sort(kids, new java.util.Comparator<File>() {
            public int compare(File a, File b) { return a.getName().compareTo(b.getName()); }
        });
        for (File k : kids) {
            String n = k.getName();
            if (k.isDirectory()) {
                if ("target".equals(n) || "build".equals(n) || ".git".equals(n) || ".idea".equals(n)
                        || "node_modules".equals(n) || "out".equals(n) || "bin".equals(n)) continue;
                walkWatch(k, out, depth + 1);
            } else if (k.isFile()) {
                out.put(k.getAbsolutePath(), k.length() + ":" + k.lastModified());
            }
        }
    }

    private static List<String> diffSnapshots(Map<String, String> oldSnap, Map<String, String> newSnap) {
        Set<String> changed = new LinkedHashSet<String>();
        for (Map.Entry<String, String> e : newSnap.entrySet()) {
            if (!e.getValue().equals(oldSnap.get(e.getKey()))) changed.add(e.getKey());
        }
        for (String k : oldSnap.keySet()) {
            if (!newSnap.containsKey(k)) changed.add(k);
        }
        return new ArrayList<String>(changed);
    }

    // ------------------------------------------------------------------ config / init

    private static Map<String, Object> configInfo(ProjectConfig cfg) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", true);
        out.put("status", "config");
        out.put("project", cfg.describe());
        out.put("configFiles", new ArrayList<String>(cfg.configFiles));
        Map<String, Object> eff = new LinkedHashMap<String, Object>();
        eff.put("module", cfg.moduleRel);
        eff.put("mainClass", cfg.mainClass);
        eff.put("layer", cfg.layer);
        eff.put("allowExperimental", cfg.allowExperimental);
        eff.put("port", cfg.port);
        eff.put("contextPath", cfg.contextPath);
        eff.put("healthUrl", cfg.healthUrl);
        eff.put("readyPattern", cfg.readyPattern);
        eff.put("javaHome", cfg.javaHome);
        eff.put("buildJavaHome", cfg.buildJavaHome);
        eff.put("jbrHome", cfg.jbrHome);
        eff.put("jbrMajor", cfg.jbrMajor);
        eff.put("hsaJar", cfg.hsaJar);
        eff.put("mavenExecutable", cfg.mavenExecutable);
        eff.put("mavenArgs", cfg.mavenArgs);
        eff.put("gradleExecutable", cfg.gradleExecutable);
        eff.put("gradleArgs", cfg.gradleArgs);
        eff.put("jvmArgs", cfg.jvmArgs);
        eff.put("programArgs", cfg.programArgs);
        eff.put("springProfiles", cfg.springProfiles);
        eff.put("extraClasspath", cfg.extraClasspath);
        eff.put("classRoots", cfg.classRoots);
        eff.put("compileCommand", cfg.compileCommand);
        eff.put("envKeys", new ArrayList<String>(cfg.env.keySet()));
        eff.put("startTimeoutSec", cfg.startTimeoutSec);
        eff.put("reloadTimeoutMs", cfg.reloadTimeoutMs);
        eff.put("springReloadDelayMs", cfg.springReloadDelayMs);
        eff.put("autoRestartOnUnsupported", cfg.autoRestartOnUnsupported);
        eff.put("verifyUrl", cfg.verifyUrl);
        eff.put("verifyExpect", cfg.verifyExpect);
        eff.put("verifyCommand", cfg.verifyCommand);
        eff.put("verifyTimeoutSec", cfg.verifyTimeoutSec);
        eff.put("watchPaths", cfg.watchPaths);
        eff.put("watchIntervalMs", cfg.watchIntervalMs);
        eff.put("watchDebounceMs", cfg.watchDebounceMs);
        out.put("effective", eff);
        return out;
    }

    private static Outcome init(ProjectContext ctx, Options opts) {
        File root = ctx.cfg.projectRoot;
        File target = new File(root, ".liven.json");
        boolean force = opts.bool("force");
        if (target.isFile() && !force) {
            Map<String, Object> out = Json.map("ok", true, "status", "already_exists",
                    "path", target.getAbsolutePath(), "nextAction", "edit .liven.json or run liven doctor");
            return new Outcome(out, 0, null);
        }
        if (new File(root, ".hotdev.json").isFile() && !force && !target.isFile()) {
            Map<String, Object> out = Json.map("ok", true, "status", "legacy_config_present",
                    "path", new File(root, ".hotdev.json").getAbsolutePath(),
                    "nextAction", "liven reads .hotdev.json; rename to .liven.json when convenient");
            return new Outcome(out, 0, null);
        }
        String moduleRel = ctx.cfg.moduleRel;
        // Heuristic module detection: direct child build modules containing a Spring Boot/main class.
        if (moduleRel == null || moduleRel.isEmpty()) {
            List<String> candidates = new ArrayList<String>();
            File[] kids = root.listFiles();
            if (kids != null) {
                for (File k : kids) {
                    if (!k.isDirectory()) continue;
                    if (!new File(k, "pom.xml").isFile() && !new File(k, "build.gradle").isFile()
                            && !new File(k, "build.gradle.kts").isFile()) continue;
                    if (hasMainSource(new File(k, "src/main/java"))) candidates.add(k.getName());
                }
            }
            if (candidates.size() == 1) moduleRel = candidates.get(0);
        }
        ProjectConfig probeCfg = new ProjectConfig();
        probeCfg.projectRoot = root;
        probeCfg.moduleRel = moduleRel == null ? "" : moduleRel;
        probeCfg.moduleDir = probeCfg.moduleRel.isEmpty() ? root : new File(root, probeCfg.moduleRel);
        ProjectContext probe = new ProjectContext(probeCfg);
        try { probe.detectStatic(); } catch (Exception ignored) {}
        String mainClass = null;
        try { mainClass = probe.mainClass(); } catch (Exception ignored) {}

        Map<String, Object> conf = new LinkedHashMap<String, Object>();
        if (moduleRel != null && !moduleRel.isEmpty()) conf.put("module", moduleRel);
        if (mainClass != null && !mainClass.isEmpty()) conf.put("mainClass", mainClass);
        conf.put("layer", "auto");
        try {
            Util.writeTextAtomic(target, Json.stringify(conf) + "\n");
        } catch (IOException e) {
            throw new LivenException(5, "Cannot write " + target + ": " + e.getMessage());
        }
        Map<String, Object> out = Json.map("ok", true, "status", "created",
                "path", target.getAbsolutePath(), "config", conf,
                "nextAction", "review .liven.json, then run liven doctor && liven up");
        return new Outcome(out, 0, null);
    }

    private static boolean hasMainSource(File srcRoot) {
        if (srcRoot == null || !srcRoot.isDirectory()) return false;
        List<File> files = Util.listFilesRecursive(srcRoot);
        for (File f : files) {
            if (!f.getName().endsWith(".java")) continue;
            try {
                String s = Util.readText(f);
                if (s.contains("@SpringBootApplication") || s.contains("static void main(")) return true;
            } catch (IOException ignored) {}
        }
        return false;
    }

    // ------------------------------------------------------------------ setup

    private static final String HSA_PINNED_VERSION = "2.0.5";
    private static final String HSA_DOWNLOAD_URL =
            "https://repo1.maven.org/maven2/org/hotswapagent/hotswap-agent/2.0.5/hotswap-agent-2.0.5.jar";
    private static final String HSA_PINNED_SHA256 =
            "85c1e1bea360303dabbc66e4a75e2de7630da5db401edbf3aaddb200bf970f77";

    private static Outcome setup(ProjectConfig cfg, Options opts) {
        File home = Util.livenHome().toFile();
        ProjectContext ctx = new ProjectContext(cfg);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        List<String> actions = new ArrayList<String>();
        List<String> warnings = new ArrayList<String>();
        boolean force = opts.bool("force");
        boolean offline = opts.bool("offline") || opts.bool("no-download");

        String jbrInstall = null;
        String hsaInstall = null;

        if (opts.has("hsa-jar")) {
            File src = new File(opts.get("hsa-jar", ""));
            if (!src.isFile()) throw new LivenException(2, "HSA jar not found: " + src);
            String ver = jarVersion(src);
            if (ver.isEmpty()) ver = "unknown";
            File dir = new File(home, "tools/hsa/" + ver);
            if (!dir.mkdirs() && !dir.isDirectory()) throw new LivenException(5, "Cannot create " + dir);
            File dst = new File(dir, "hotswap-agent.jar");
            try {
                Util.writeBytes(dst, Util.readBytes(src));
            } catch (IOException e) {
                throw new LivenException(5, "Cannot install HSA jar: " + e.getMessage());
            }
            hsaInstall = dst.getAbsolutePath();
            actions.add("installed_hsa:" + ver);
            Map<String, Object> ih = Json.map("path", hsaInstall, "version", ver, "sha256", Util.fileSha(dst));
            String sha = Util.fileSha(dst);
            if (!HSA_PINNED_SHA256.equals(sha)) ih.put("warning", "sha256 differs from pinned HotSwapAgent " + HSA_PINNED_VERSION);
            out.put("installedHsa", ih);
        }

        // Auto-download pinned HotSwapAgent 2.0.5 when missing or invalid; verify SHA-256 before installing.
        File pinnedDir = new File(home, "tools/hsa/" + HSA_PINNED_VERSION);
        File pinnedJar = new File(pinnedDir, "hotswap-agent.jar");
        boolean pinnedValid = pinnedJar.isFile() && HSA_PINNED_SHA256.equals(Util.fileSha(pinnedJar));
        if (!offline && (force || !pinnedValid)) {
            if (!pinnedDir.mkdirs() && !pinnedDir.isDirectory()) throw new LivenException(5, "Cannot create " + pinnedDir);
            Util.DownloadResult dr = Util.httpDownload(HSA_DOWNLOAD_URL, 30000, 32 * 1024 * 1024);
            if (!dr.ok) {
                if (pinnedJar.isFile() && !force) {
                    warnings.add("hsa_download_failed_using_existing:" + dr.error);
                } else {
                    throw new LivenException(3, "Failed to download HotSwapAgent " + HSA_PINNED_VERSION + ": " + dr.error,
                            Json.map("status", "hsa_download_failed", "url", HSA_DOWNLOAD_URL, "error", dr.error,
                                    "nextAction", "check network or run liven setup --hsa-jar <hotswap-agent.jar>"));
                }
            } else {
                String sha = Util.sha256Hex(dr.bytes);
                if (!HSA_PINNED_SHA256.equals(sha)) {
                    throw new LivenException(3, "Downloaded HotSwapAgent sha256 mismatch: " + sha,
                            Json.map("status", "hsa_checksum_failed", "url", HSA_DOWNLOAD_URL,
                                    "expectedSha256", HSA_PINNED_SHA256, "actualSha256", sha));
                }
                File tmp = new File(pinnedDir, "hotswap-agent.jar.tmp");
                try {
                    Util.writeBytes(tmp, dr.bytes);
                    try {
                        java.nio.file.Files.move(tmp.toPath(), pinnedJar.toPath(),
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                    } catch (Exception e) {
                        java.nio.file.Files.move(tmp.toPath(), pinnedJar.toPath(),
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (IOException e) {
                    throw new LivenException(5, "Cannot write HSA jar: " + e.getMessage());
                }
                actions.add("downloaded_hsa:" + HSA_PINNED_VERSION);
                hsaInstall = pinnedJar.getAbsolutePath();
                out.put("downloadedHsa", Json.map("path", hsaInstall, "version", HSA_PINNED_VERSION,
                        "sha256", HSA_PINNED_SHA256, "url", HSA_DOWNLOAD_URL));
            }
        } else if (!pinnedValid) {
            if (offline) warnings.add("hsa_missing_offline (provide --hsa-jar <path> or run setup online)");
            else if (pinnedJar.isFile()) warnings.add("hsa_sha256_mismatch (run setup --force to redownload)");
        }

        // Explicit JBR registration (validates strictly).
        if (opts.has("jbr-home")) {
            File srcHome = new File(opts.get("jbr-home", ""));
            ProjectContext.JavaInfo ji = ctx.inspectJava(srcHome);
            if (ji.exe == null) throw new LivenException(2, "Not a Java home (bin/java missing): " + srcHome);
            if (!ji.isJbr) throw new LivenException(2, "Not a JetBrains Runtime (JBR): " + srcHome);
            if (!ji.enhancedRedefinition) throw new LivenException(2, "JBR does not support -XX:+AllowEnhancedClassRedefinition: " + srcHome);
            if (ji.major < 17) throw new LivenException(2, "JBR major version " + ji.major + " < 17 is not supported");
            File targetDir = new File(home, "tools/jbr/" + ji.major);
            if (!targetDir.mkdirs() && !targetDir.isDirectory()) throw new LivenException(5, "Cannot create " + targetDir);
            String canonSrc = Util.canonicalPath(srcHome);
            String canonTarget = Util.canonicalPath(targetDir);
            if (!canonSrc.equals(canonTarget)) {
                try {
                    Util.writeText(new File(targetDir, "path.txt"), canonSrc + "\n");
                } catch (IOException e) {
                    throw new LivenException(5, "Cannot write pointer: " + e.getMessage());
                }
            }
            jbrInstall = canonSrc;
            actions.add("registered_jbr:" + ji.major);
            out.put("installedJbr", Json.map("major", ji.major, "version", ji.version, "home", canonSrc,
                    "pointer", targetDir.getAbsolutePath()));
        }

        // Auto-discover local JBRs (managed pointers, config/env, PATH, common JetBrains locations).
        for (File cand : discoverJbrCandidates(ctx)) {
            ProjectContext.JavaInfo ji = ctx.inspectJava(cand);
            if (ji.exe == null || !ji.isJbr || !ji.enhancedRedefinition || ji.major < 17) continue;
            File targetDir = new File(home, "tools/jbr/" + ji.major);
            File ptr = new File(targetDir, "path.txt");
            String canonSrc = Util.canonicalPath(cand);
            String existing = "";
            if (ptr.isFile()) {
                try { existing = Util.readText(ptr).trim(); } catch (IOException ignored) {}
            }
            boolean existingValid = false;
            if (!existing.isEmpty()) {
                ProjectContext.JavaInfo ej = ctx.inspectJava(new File(existing));
                existingValid = ej.exe != null && ej.isJbr && ej.enhancedRedefinition && ej.major == ji.major;
            }
            if (existingValid) continue;
            if (!targetDir.mkdirs() && !targetDir.isDirectory()) continue;
            try {
                Util.writeText(ptr, canonSrc + "\n");
                actions.add("discovered_jbr:" + ji.major);
                out.put("discoveredJbr" + ji.major, Json.map("major", ji.major, "version", ji.version, "home", canonSrc));
            } catch (IOException e) {
                warnings.add("cannot_write_jbr_pointer:" + ptr + ":" + e.getMessage());
            }
        }

        // Ensure each registered JBR has the HotSwapAgent fatjar slot (copy from installed pinned jar when needed).
        File toolsHsa = pinnedJar.isFile() ? pinnedJar : new File(home, "tools/hsa/" + ctx.cfg.hsaVersion + "/hotswap-agent.jar");
        File jbrRoot = new File(home, "tools/jbr");
        File[] jbrKids = jbrRoot.listFiles();
        if (jbrKids != null && toolsHsa.isFile()) {
            for (File d : jbrKids) {
                if (!d.isDirectory()) continue;
                File ptr = new File(d, "path.txt");
                String target = d.getAbsolutePath();
                if (ptr.isFile()) {
                    try { target = Util.readText(ptr).trim(); } catch (IOException ignored) {}
                }
                File slot = new File(new File(target), "lib/hotswap/hotswap-agent.jar");
                if (!slot.isFile() || !Util.fileSha(slot).equals(Util.fileSha(toolsHsa))) {
                    try {
                        File parent = slot.getParentFile();
                        if (parent != null && (parent.isDirectory() || parent.mkdirs())) {
                            Util.writeBytes(slot, Util.readBytes(toolsHsa));
                            actions.add("installed_hsa_to_jbr:" + d.getName());
                            out.put("installedHsaToJbr", slot.getAbsolutePath());
                        }
                    } catch (IOException e) {
                        warnings.add("cannot_copy_hsa_to_jbr:" + slot + ":" + e.getMessage());
                    }
                }
            }
        }

        // report current installs
        List<Map<String, Object>> jbrList = new ArrayList<Map<String, Object>>();
        if (jbrKids != null) {
            java.util.Arrays.sort(jbrKids, new java.util.Comparator<File>() {
                public int compare(File a, File b) { return a.getName().compareTo(b.getName()); }
            });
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
            java.util.Arrays.sort(hsaKids, new java.util.Comparator<File>() {
                public int compare(File a, File b) { return a.getName().compareTo(b.getName()); }
            });
            for (File d : hsaKids) {
                File jar = new File(d, "hotswap-agent.jar");
                if (jar.isFile()) {
                    hsaList.add(Json.map("version", d.getName(), "path", jar.getAbsolutePath(),
                            "sha256", Util.fileSha(jar)));
                }
            }
        }
        out.put("ok", true);
        out.put("status", actions.isEmpty() ? "up_to_date" : "installed");
        out.put("actions", actions);
        if (!warnings.isEmpty()) out.put("warnings", warnings);
        out.put("livenHome", home.getAbsolutePath());
        out.put("tools", Json.map("jbr", jbrList, "hsa", hsaList));
        out.put("usage", "liven setup [--offline] [--force] [--jbr-home <JBR dir>] [--hsa-jar <hotswap-agent.jar>]");
        return new Outcome(out, 0, null);
    }

    private static List<File> discoverJbrCandidates(ProjectContext ctx) {
        List<String> paths = new ArrayList<String>();
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<String>();
        // Registered pointers first.
        File root = new File(Util.livenHome().toFile(), "tools/jbr");
        File[] kids = root.listFiles();
        if (kids != null) {
            for (File d : kids) {
                File ptr = new File(d, "path.txt");
                if (ptr.isFile()) {
                    try { paths.add(Util.readText(ptr).trim()); } catch (IOException ignored) {}
                }
            }
        }
        addPath(paths, ctx.cfg.jbrHome);
        addPath(paths, Util.env("LIVEN_JBR_HOME"));
        addPath(paths, Util.env("JAVA_HOME"));
        String javaOnPath = Util.which("java");
        if (javaOnPath != null) {
            File jf = new File(javaOnPath).getAbsoluteFile();
            File bin = jf.getParentFile();
            if (bin != null && bin.getParentFile() != null) addPath(paths, bin.getParentFile().getAbsolutePath());
        }
        String pf = Util.env("ProgramFiles");
        String pf86 = Util.env("ProgramFiles(x86)");
        String local = Util.env("LOCALAPPDATA");
        if (pf != null) {
            addGlobJbr(paths, new File(pf, "JetBrains"));
            addGlobJbr(paths, new File(pf, "Android/Android Studio"));
        }
        if (pf86 != null) addGlobJbr(paths, new File(pf86, "JetBrains"));
        if (local != null) {
            addGlobJbr(paths, new File(local, "JetBrains"));
            addGlobJbr(paths, new File(local, "Programs"));
            addGlobJbr(paths, new File(local, "JetBrains/Toolbox/apps"));
        }
        // macOS/Linux conventional locations.
        File apps = new File("/Applications");
        File[] appKids = apps.listFiles();
        if (appKids != null) {
            for (File a : appKids) {
                if (a.isDirectory() && a.getName().endsWith(".app")) {
                    addPath(paths, new File(a, "Contents/jbr/Contents/Home").getAbsolutePath());
                }
            }
        }
        String userHome = System.getProperty("user.home", "");
        File jdks = new File(userHome, ".jdks");
        File[] jdkKids = jdks.listFiles();
        if (jdkKids != null) for (File d : jdkKids) if (d.isDirectory()) addPath(paths, d.getAbsolutePath());
        File localShare = new File(userHome, ".local/share/JetBrains");
        File[] lsKids = localShare.listFiles();
        if (lsKids != null) for (File d : lsKids) if (d.isDirectory()) addPath(paths, new File(d, "jbr").getAbsolutePath());
        File[] optKids = new File("/opt").listFiles();
        if (optKids != null) for (File d : optKids) if (d.isDirectory()) addPath(paths, new File(d, "jbr").getAbsolutePath());

        List<File> out = new ArrayList<File>();
        for (String p : paths) {
            if (p == null || p.trim().isEmpty()) continue;
            File f = new File(p.trim());
            if (!f.isDirectory()) continue;
            String canon = Util.canonicalPath(f);
            if (seen.add(canon)) out.add(f.getAbsoluteFile());
        }
        return out;
    }

    private static void addPath(List<String> paths, String p) {
        if (p != null && !p.trim().isEmpty()) paths.add(p.trim());
    }

    private static void addGlobJbr(List<String> paths, File parent) {
        File[] kids = parent.listFiles();
        if (kids == null) return;
        for (File d : kids) {
            if (!d.isDirectory()) continue;
            addPath(paths, new File(d, "jbr").getAbsolutePath());
            if ("apps".equals(parent.getName())) {
                // JetBrains Toolbox: apps/<product>/<channel>/<build>/jbr
                File[] channels = d.listFiles();
                if (channels != null) {
                    for (File ch : channels) {
                        if (!ch.isDirectory()) continue;
                        File[] builds = ch.listFiles();
                        if (builds == null) continue;
                        for (File b : builds) if (b.isDirectory()) addPath(paths, new File(b, "jbr").getAbsolutePath());
                    }
                }
            }
        }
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
            File f = new File(Liven.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (f.isFile() && f.getName().endsWith(".jar")) return f;
        } catch (Exception ignored) {}
        String env = Util.env("LIVEN_JAR");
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

    private static String lastLogLine(ProjectContext ctx) {
        String app = readAll(ctx.appLog);
        List<String> lines = Util.splitLines(app);
        for (int i = lines.size() - 1; i >= 0; i--) {
            String l = lines.get(i).trim();
            if (!l.isEmpty()) return l;
        }
        String err = readAll(ctx.appErrLog);
        lines = Util.splitLines(err);
        for (int i = lines.size() - 1; i >= 0; i--) {
            String l = lines.get(i).trim();
            if (!l.isEmpty()) return l;
        }
        return "";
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
