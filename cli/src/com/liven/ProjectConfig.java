package com.liven;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Project configuration loaded from .liven.json (legacy .hotdev.json also accepted) plus CLI overrides. */
public final class ProjectConfig {
    public File projectRoot;
    public String moduleRel = "";
    public File moduleDir;
    public String moduleExplicit; // value from config/CLI, may be null

    public String mainClass;
    public String layer = "auto"; // auto | L1 | L2 | L3
    public boolean allowExperimental;
    public int port; // 0 = auto/unknown
    public String contextPath; // null = auto
    public String healthUrl;
    public String readyPattern;
    public String javaHome;
    public String buildJavaHome;
    public String jbrHome;
    public String jbrMajor; // optional forced JBR major dir name
    public String hsaJar;
    public String hsaVersion = "2.0.5";
    public List<String> mavenArgs = new ArrayList<String>();
    public String mavenExecutable;
    public List<String> gradleArgs = new ArrayList<String>();
    public String gradleExecutable;
    public List<String> programArgs = new ArrayList<String>();
    public List<String> jvmArgs = new ArrayList<String>();
    public List<String> springProfiles = new ArrayList<String>();
    public Map<String, String> env = new LinkedHashMap<String, String>();
    public List<String> extraClasspath = new ArrayList<String>();
    public List<String> classRoots = new ArrayList<String>();
    public List<String> compileCommand = new ArrayList<String>();
    public int startTimeoutSec = 120;
    public int reloadTimeoutMs = 10000;
    public int springReloadDelayMs = 1600;
    public boolean autoRestartOnUnsupported;
    public List<String> verifyCommand = new ArrayList<String>();
    public String verifyUrl;
    public String verifyExpect;
    public int verifyTimeoutSec = 30;
    public List<String> watchPaths = new ArrayList<String>();
    public int watchIntervalMs = 600;
    public int watchDebounceMs = 500;
    public Map<String, Object> raw = new LinkedHashMap<String, Object>();
    public String configSource = "(defaults)";
    public List<String> configFiles = new ArrayList<String>();

    public static ProjectConfig load(File projectRoot, Options opts) {
        ProjectConfig c = new ProjectConfig();
        c.projectRoot = projectRoot.getAbsoluteFile();

        // Layering (later overrides scalars; arrays append and env maps merge):
        // global ~/.liven/config.json -> root project -> module project -> root local -> module local -> CLI.
        File globalFile = new File(Util.homeDir(), "config.json");
        File rootCfg = configFile(projectRoot);
        File rootLocalFile = new File(projectRoot, ".liven.local.json");
        Map<String, Object> globalMap = readJson(globalFile);
        Map<String, Object> rootProjMap = readJson(rootCfg);
        Map<String, Object> rootLocalMap = readJson(rootLocalFile);

        Map<String, Object> pre = new LinkedHashMap<String, Object>();
        mergeMap(pre, globalMap);
        mergeMap(pre, rootProjMap);
        mergeMap(pre, rootLocalMap);

        c.moduleExplicit = opts != null && opts.has("module")
                ? opts.get("module", null)
                : Json.str(pre, "module", null);
        c.moduleRel = c.moduleExplicit == null ? "" : c.moduleExplicit.replace('\\', '/');
        while (c.moduleRel.startsWith("/")) c.moduleRel = c.moduleRel.substring(1);
        while (c.moduleRel.endsWith("/") && c.moduleRel.length() > 0) c.moduleRel = c.moduleRel.substring(0, c.moduleRel.length() - 1);
        c.moduleDir = c.moduleRel.isEmpty() ? c.projectRoot : new File(c.projectRoot, c.moduleRel);

        File moduleJsonFile = c.moduleDir.equals(c.projectRoot) ? null : configFile(c.moduleDir);
        File moduleLocalFile = c.moduleDir.equals(c.projectRoot) ? null : new File(c.moduleDir, ".liven.local.json");
        Map<String, Object> moduleProjMap = readJson(moduleJsonFile);
        Map<String, Object> moduleLocalMap = readJson(moduleLocalFile);

        Map<String, Object> merged = new LinkedHashMap<String, Object>();
        List<File> loadedFiles = new ArrayList<File>();
        addLayer(merged, loadedFiles, globalFile, globalMap);
        addLayer(merged, loadedFiles, rootCfg, rootProjMap);
        addLayer(merged, loadedFiles, moduleJsonFile, moduleProjMap);
        addLayer(merged, loadedFiles, rootLocalFile, rootLocalMap);
        addLayer(merged, loadedFiles, moduleLocalFile, moduleLocalMap);
        for (File f : loadedFiles) c.configFiles.add(f.getPath());
        if (!c.configFiles.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (String p : c.configFiles) {
                if (sb.length() > 0) sb.append(" + ");
                sb.append(p);
            }
            c.configSource = sb.toString();
        }

        c.raw = merged;
        c.applyMap(merged);
        c.applyOptions(opts);
        return c;
    }

    private static void addLayer(Map<String, Object> merged, List<File> loadedFiles, File f, Map<String, Object> json) {
        if (json == null || f == null) return;
        mergeMap(merged, json);
        if (!loadedFiles.contains(f)) loadedFiles.add(f);
    }

    /** Precedence: root project .liven.json (legacy .hotdev.json accepted) -> module project config. */
    private static File configFile(File dir) {
        File f = new File(dir, ".liven.json");
        if (f.isFile()) return f;
        File legacy = new File(dir, ".hotdev.json");
        return legacy.isFile() ? legacy : null;
    }

    @SuppressWarnings("unchecked")
    private static void mergeMap(Map<String, Object> into, Map<String, Object> from) {
        if (from == null) return;
        for (Map.Entry<String, Object> e : from.entrySet()) {
            Object nv = e.getValue();
            Object ov = into.get(e.getKey());
            if (nv instanceof Map && ov instanceof Map) {
                Map<String, Object> m = new LinkedHashMap<String, Object>((Map<String, Object>) ov);
                mergeMap(m, (Map<String, Object>) nv);
                into.put(e.getKey(), m);
            } else if (nv instanceof List && ov instanceof List) {
                List<Object> m = new ArrayList<Object>((List<Object>) ov);
                for (Object o : (List<Object>) nv) if (!m.contains(o)) m.add(o);
                into.put(e.getKey(), m);
            } else {
                into.put(e.getKey(), nv);
            }
        }
    }

    private static Map<String, Object> readJson(File f) {
        if (f == null || !f.isFile()) return null;
        try {
            Object v = Json.parse(Util.readText(f));
            if (v instanceof Map) return Json.asMap(v);
            throw new IllegalArgumentException("Top-level JSON must be an object: " + f);
        } catch (IOException e) {
            throw new LivenException(2, "Cannot read " + f + ": " + e.getMessage());
        }
    }

    private void applyMap(Map<String, Object> m) {
        mainClass = firstNonEmpty(Json.str(m, "mainClass", null), mainClass);
        layer = firstNonEmpty(Json.str(m, "layer", null), layer);
        allowExperimental = Json.bool(m, "allowExperimental", allowExperimental);
        port = Json.integer(m, "port", port);
        contextPath = firstNonEmpty(Json.str(m, "contextPath", null), contextPath);
        healthUrl = firstNonEmpty(Json.str(m, "healthUrl", null), healthUrl);
        readyPattern = firstNonEmpty(Json.str(m, "readyPattern", null), readyPattern);
        javaHome = firstNonEmpty(Json.str(m, "javaHome", null), javaHome);
        buildJavaHome = firstNonEmpty(Json.str(m, "buildJavaHome", null), buildJavaHome);
        jbrHome = firstNonEmpty(Json.str(m, "jbrHome", null), jbrHome);
        jbrMajor = firstNonEmpty(Json.str(m, "jbrMajor", null), jbrMajor);
        hsaJar = firstNonEmpty(Json.str(m, "hsaJar", null), hsaJar);
        hsaVersion = firstNonEmpty(Json.str(m, "hsaVersion", null), hsaVersion);
        mavenExecutable = firstNonEmpty(Json.str(m, "mavenExecutable", null), mavenExecutable);
        gradleExecutable = firstNonEmpty(Json.str(m, "gradleExecutable", null), gradleExecutable);
        appendList(mavenArgs, Json.stringList(m, "mavenArgs"));
        appendList(gradleArgs, Json.stringList(m, "gradleArgs"));
        appendList(programArgs, Json.stringList(m, "programArgs"));
        appendList(jvmArgs, Json.stringList(m, "jvmArgs"));
        appendList(springProfiles, Json.stringList(m, "springProfiles"));
        appendList(extraClasspath, Json.stringList(m, "extraClasspath"));
        appendList(classRoots, Json.stringList(m, "classRoots"));
        appendList(compileCommand, Json.stringList(m, "compileCommand"));
        appendList(verifyCommand, Json.stringList(m, "verifyCommand"));
        verifyUrl = firstNonEmpty(Json.str(m, "verifyUrl", null), verifyUrl);
        verifyExpect = firstNonEmpty(Json.str(m, "verifyExpect", null), verifyExpect);
        verifyTimeoutSec = Json.integer(m, "verifyTimeoutSec", verifyTimeoutSec);
        appendList(watchPaths, Json.stringList(m, "watchPaths"));
        watchIntervalMs = Json.integer(m, "watchIntervalMs", watchIntervalMs);
        watchDebounceMs = Json.integer(m, "watchDebounceMs", watchDebounceMs);
        startTimeoutSec = Json.integer(m, "startTimeoutSec", startTimeoutSec);
        reloadTimeoutMs = Json.integer(m, "reloadTimeoutMs", reloadTimeoutMs);
        springReloadDelayMs = Json.integer(m, "springReloadDelayMs", springReloadDelayMs);
        autoRestartOnUnsupported = Json.bool(m, "autoRestartOnUnsupported", autoRestartOnUnsupported);
        Object envObj = m.get("env");
        if (envObj instanceof Map) {
            for (Map.Entry<String, Object> e : Json.asMap(envObj).entrySet()) {
                if (e.getValue() != null) env.put(e.getKey(), String.valueOf(e.getValue()));
            }
        }
        Object mv = m.get("maven");
        if (mv instanceof Map) {
            Map<String, Object> mm = Json.asMap(mv);
            mavenExecutable = firstNonEmpty(Json.str(mm, "executable", null), mavenExecutable);
            appendList(mavenArgs, Json.stringList(mm, "args"));
        }
        Object gv = m.get("gradle");
        if (gv instanceof Map) {
            Map<String, Object> gm = Json.asMap(gv);
            gradleExecutable = firstNonEmpty(Json.str(gm, "executable", null), gradleExecutable);
            appendList(gradleArgs, Json.stringList(gm, "args"));
        }
    }

    private void applyOptions(Options o) {
        if (o == null) return;
        if (o.has("main-class")) mainClass = o.get("main-class", mainClass);
        if (o.has("layer")) layer = o.get("layer", layer);
        if (o.has("java-home")) javaHome = o.get("java-home", javaHome);
        if (o.has("build-java-home")) buildJavaHome = o.get("build-java-home", buildJavaHome);
        if (o.has("jbr-home")) jbrHome = o.get("jbr-home", jbrHome);
        if (o.has("jbr-major")) jbrMajor = o.get("jbr-major", jbrMajor);
        if (o.has("hsa-jar")) hsaJar = o.get("hsa-jar", hsaJar);
        if (o.has("port")) port = o.intValue("port", port);
        if (o.has("context-path")) contextPath = o.get("context-path", contextPath);
        if (o.has("health-url")) healthUrl = o.get("health-url", healthUrl);
        if (o.has("ready-pattern")) readyPattern = o.get("ready-pattern", readyPattern);
        if (o.has("verify-url")) verifyUrl = o.get("verify-url", verifyUrl);
        if (o.has("verify-expect")) verifyExpect = o.get("verify-expect", verifyExpect);
        if (o.has("verify-timeout")) verifyTimeoutSec = o.intValue("verify-timeout", verifyTimeoutSec);
        if (o.has("verify-command")) {
            for (String s : o.list("verify-command")) verifyCommand.add(s);
        }
        if (o.has("watch-path")) {
            for (String s : o.list("watch-path")) watchPaths.add(s);
        }
        if (o.has("watch-interval")) watchIntervalMs = o.intValue("watch-interval", watchIntervalMs);
        if (o.has("watch-debounce")) watchDebounceMs = o.intValue("watch-debounce", watchDebounceMs);
        if (o.bool("allow-experimental")) allowExperimental = true;
        if (o.has("maven-arg")) {
            for (String s : o.list("maven-arg")) mavenArgs.add(s);
        }
        if (o.has("jvm-arg")) {
            for (String s : o.list("jvm-arg")) jvmArgs.add(s);
        }
        if (o.has("program-arg")) {
            for (String s : o.list("program-arg")) programArgs.add(s);
        }
        if (o.has("extra-classpath")) {
            for (String s : o.list("extra-classpath")) extraClasspath.add(s);
        }
    }

    public boolean isUsable() {
        return moduleDir != null && moduleDir.isDirectory();
    }

    private static void appendList(List<String> into, List<String> from) {
        for (String s : from) if (s != null && !s.isEmpty() && !into.contains(s)) into.add(s);
    }

    private static String firstNonEmpty(String a, String b) {
        return a != null && !a.isEmpty() ? a : b;
    }

    /** User-facing project description for JSON output. */
    public Map<String, Object> describe() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("projectRoot", projectRoot.getAbsolutePath());
        m.put("moduleDir", moduleDir.getAbsolutePath());
        m.put("module", moduleRel);
        m.put("configSource", configSource);
        m.put("configFiles", new ArrayList<String>(configFiles));
        m.put("layer", layer);
        return m;
    }
}
