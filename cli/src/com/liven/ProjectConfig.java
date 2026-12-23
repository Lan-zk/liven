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
    public Map<String, Object> raw = new LinkedHashMap<String, Object>();
    public String configSource = "(defaults)";

    public static ProjectConfig load(File projectRoot, Options opts) {
        ProjectConfig c = new ProjectConfig();
        c.projectRoot = projectRoot.getAbsoluteFile();
        File rootCfg = configFile(projectRoot);
        Map<String, Object> rootJson = rootCfg == null ? null : readJson(rootCfg);
        Map<String, Object> merged = new LinkedHashMap<String, Object>();
        if (rootJson != null) {
            mergeMap(merged, rootJson);
            c.configSource = rootCfg.getPath();
        }
        c.moduleExplicit = opts.get("module", Json.str(rootJson == null ? null : rootJson, "module", null));
        if (c.moduleExplicit == null) c.moduleExplicit = Json.str(rootJson, "module", null);
        c.moduleRel = c.moduleExplicit == null ? "" : c.moduleExplicit.replace('\\', '/');
        while (c.moduleRel.startsWith("/")) c.moduleRel = c.moduleRel.substring(1);
        while (c.moduleRel.endsWith("/") && c.moduleRel.length() > 0) c.moduleRel = c.moduleRel.substring(0, c.moduleRel.length() - 1);
        c.moduleDir = c.moduleRel.isEmpty() ? c.projectRoot : new File(c.projectRoot, c.moduleRel);
        File moduleJsonFile = c.moduleDir.equals(c.projectRoot) ? null : configFile(c.moduleDir);
        if (moduleJsonFile != null) {
            Map<String, Object> mj = readJson(moduleJsonFile);
            if (mj != null) {
                mergeMap(merged, mj);
                c.configSource = c.configSource + " + " + moduleJsonFile.getPath();
            }
        }
        c.raw = merged;
        c.applyMap(merged);
        c.applyOptions(opts);
        return c;
    }

    private static File configFile(File dir) {
        File f = new File(dir, ".liven.json");
        if (f.isFile()) return f;
        File legacy = new File(dir, ".hotdev.json");
        return legacy.isFile() ? legacy : null;
    }

    @SuppressWarnings("unchecked")
    private static void mergeMap(Map<String, Object> into, Map<String, Object> from) {
        for (Map.Entry<String, Object> e : from.entrySet()) {
            Object nv = e.getValue();
            Object ov = into.get(e.getKey());
            if (nv instanceof Map && ov instanceof Map) {
                Map<String, Object> m = new LinkedHashMap<String, Object>((Map<String, Object>) ov);
                mergeMap(m, (Map<String, Object>) nv);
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
        m.put("layer", layer);
        return m;
    }
}
