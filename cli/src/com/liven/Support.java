package com.liven;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Layer evaluation / doctor report. */
public final class Support {
    private Support() {}

    public static final class LayerEval {
        public String layer;
        public boolean available;
        public String supportLevel = "unsupported"; // tested | experimental | unsupported
        public List<String> blockers = new ArrayList<String>();
        public List<String> warnings = new ArrayList<String>();
        public Map<String, Object> capabilities = new LinkedHashMap<String, Object>();

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("layer", layer);
            m.put("available", available);
            m.put("supportLevel", supportLevel);
            m.put("blockers", blockers);
            m.put("warnings", warnings);
            m.put("capabilities", capabilities);
            return m;
        }
    }

    public static final class Evaluation {
        public LayerEval l1 = new LayerEval();
        public LayerEval l2 = new LayerEval();
        public LayerEval l3 = new LayerEval();
        public String recommendedLayer;
        public List<String> warnings = new ArrayList<String>();
        public Map<String, Object> combo = new LinkedHashMap<String, Object>();

        public LayerEval get(String layer) {
            if ("L1".equalsIgnoreCase(layer)) return l1;
            if ("L2".equalsIgnoreCase(layer)) return l2;
            return l3;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("recommendedLayer", recommendedLayer);
            m.put("supportLevel", recommendedLayer == null ? "unsupported" : get(recommendedLayer).supportLevel);
            m.put("combo", combo);
            m.put("warnings", warnings);
            m.put("layers", Json.map("L1", l1.toMap(), "L2", l2.toMap(), "L3", l3.toMap()));
            return m;
        }
    }

    public static Evaluation evaluate(ProjectContext ctx) {
        Evaluation ev = new Evaluation();
        ProjectConfig cfg = ctx.cfg;
        String buildTool = ctx.detectBuildTool();
        String mainClass = ctx.mainClass();
        ProjectContext.JavaInfo pj = ctx.projectJava();
        ProjectContext.JavaInfo bj = ctx.buildJava();
        ProjectContext.JavaInfo jbr = ctx.jbrJava();
        String jbrHome = ctx.resolveJbrHome();
        String hsaJar = ctx.resolveHsaJar();
        String hsaVer = ctx.hsaVersion();
        String boot = ctx.springBootVersion;
        int bootMajor = ctx.springBootMajor;

        Map<String, Object> combo = ev.combo;
        combo.put("os", System.getProperty("os.name") + " " + System.getProperty("os.arch"));
        combo.put("buildTool", buildTool);
        combo.put("mainClass", mainClass);
        combo.put("projectJdkVersion", pj.version);
        combo.put("projectJdkMajor", pj.major);
        combo.put("projectJavaHome", pj.home);
        combo.put("buildJdkVersion", bj.version);
        combo.put("buildJdkMajor", bj.major);
        combo.put("buildJdkHome", bj.home);
        combo.put("jbrHome", jbrHome);
        combo.put("jbrVersion", jbr.version);
        combo.put("jbrMajor", jbr.major);
        combo.put("jbrIsJbr", jbr.isJbr);
        combo.put("jbrEnhanced", jbr.enhancedRedefinition);
        combo.put("hsaJar", hsaJar);
        combo.put("hsaVersion", hsaVer);
        combo.put("springBootVersion", boot);
        combo.put("springBootMajor", bootMajor);
        combo.put("module", cfg.moduleRel);

        // ---- L1 ----
        LayerEval l1 = ev.l1;
        l1.layer = "L1";
        l1.capabilities = Json.map(
                "methodBody", true,
                "structural", true,
                "structuralAdd", true,
                "inheritanceChange", false,
                "annotations", true,
                "springMetadata", "partial",
                "newClass", true,
                "deleteClass", false,
                "resources", false,
                "staticInitializer", false,
                "mechanism", "JBR enhanced redefinition + HotSwapAgent 2.0.5"
        );
        if ("none".equals(buildTool)) l1.blockers.add("no_build_tool");
        if (mainClass == null || mainClass.isEmpty()) l1.blockers.add("main_class_not_found");
        if (jbrHome.isEmpty() || jbr.exe == null) l1.blockers.add("jbr_missing");
        else {
            if (!jbr.isJbr) l1.blockers.add("runtime_is_not_jbr");
            if (!jbr.enhancedRedefinition) l1.blockers.add("jbr_enhanced_redefinition_unavailable");
            if (jbr.major > 0 && jbr.major < 17) l1.blockers.add("jbr_jdk_too_old");
        }
        if (hsaJar.isEmpty()) l1.blockers.add("hsa_missing");
        else if (!hsaVer.isEmpty() && !hsaVer.startsWith("2.0.5")) l1.warnings.add("hsa_version_not_pinned_2.0.5:" + hsaVer);
        if (bootMajor == 1) l1.blockers.add("boot1_unsupported");
        if (bootMajor == 2 && jbr.major >= 25) l1.blockers.add("boot2_jbr25_incompatible");
        if (bootMajor == 0) l1.warnings.add("spring_boot_version_unknown");
        boolean multiModule = !cfg.moduleRel.isEmpty();
        boolean multiMaven = multiModule && "maven".equals(buildTool);
        boolean nestedModule = cfg.moduleRel != null && (cfg.moduleRel.indexOf('/') >= 0 || cfg.moduleRel.indexOf('\\') >= 0);
        boolean multiL1Tested = multiMaven && !nestedModule && jbr.major == 21;
        if (!Util.WINDOWS) l1.warnings.add("non_windows_untested");
        if (multiModule && !multiL1Tested) l1.warnings.add("multi_module_untested");

        boolean tested = false;
        if (bootMajor == 0) {
            tested = false;
        } else if (!"maven".equals(buildTool)) {
            tested = false;
        } else if (jbr.major == 21 && (bootMajor == 2 && bootMinor(boot) == 7
                || bootMajor == 3 && (bootMinor(boot) == 2 || bootMinor(boot) == 5)
                || bootMajor == 4 && bootMinor(boot) == 0)) {
            tested = true;
        } else if ((jbr.major == 17 || jbr.major == 25) && bootMajor == 3 && bootMinor(boot) == 5) {
            tested = true;
        }
        if (!Util.WINDOWS) tested = false;
        if (multiModule && !multiL1Tested) tested = false;
        if (l1.blockers.isEmpty()) {
            if (tested) {
                l1.supportLevel = "tested";
                l1.available = true;
            } else {
                l1.supportLevel = "experimental";
                l1.available = cfg.allowExperimental;
            }
        }

        // ---- L2 ----
        LayerEval l2 = ev.l2;
        l2.layer = "L2";
        l2.capabilities = Json.map(
                "methodBody", true,
                "structural", false,
                "structuralAdd", false,
                "inheritanceChange", false,
                "annotations", false,
                "springMetadata", false,
                "newClass", false,
                "deleteClass", false,
                "resources", false,
                "staticInitializer", false,
                "mechanism", "self-built Java agent (Instrumentation.redefineClasses)"
        );
        ProjectContext.JavaInfo std = ctx.standardRuntimeJava();
        if ("none".equals(buildTool)) l2.blockers.add("no_build_tool");
        if (mainClass == null || mainClass.isEmpty()) l2.blockers.add("main_class_not_found");
        if (std.exe == null) l2.blockers.add("java_runtime_missing");
        if (pj.major > 0 && pj.major < 8) l2.blockers.add("jdk_too_old");
        boolean testedPlatform = isTestedPlatform();
        if (l2.blockers.isEmpty()) {
            l2.available = true;
            l2.supportLevel = testedPlatform ? "tested" : "experimental";
            if (!testedPlatform) l2.warnings.add("platform_untested:" + System.getProperty("os.name", "unknown"));
        }

        // ---- L3 ----
        LayerEval l3 = ev.l3;
        l3.layer = "L3";
        l3.capabilities = Json.map(
                "methodBody", true,
                "structural", true,
                "structuralAdd", true,
                "inheritanceChange", true,
                "annotations", true,
                "springMetadata", true,
                "newClass", true,
                "deleteClass", true,
                "resources", true,
                "staticInitializer", true,
                "restartOnly", true,
                "mechanism", "stop + full restart"
        );
        if ("none".equals(buildTool)) l3.blockers.add("no_build_tool");
        if (mainClass == null || mainClass.isEmpty()) l3.blockers.add("main_class_not_found");
        if (std.exe == null) l3.blockers.add("java_runtime_missing");
        if (l3.blockers.isEmpty()) {
            l3.available = true;
            l3.supportLevel = testedPlatform ? "tested" : "experimental";
            if (!testedPlatform) l3.warnings.add("platform_untested:" + System.getProperty("os.name", "unknown"));
        }

        // ---- recommended ----
        String requested = cfg.layer == null ? "auto" : cfg.layer;
        if ("L1".equalsIgnoreCase(requested)) ev.recommendedLayer = "L1";
        else if ("L2".equalsIgnoreCase(requested)) ev.recommendedLayer = "L2";
        else if ("L3".equalsIgnoreCase(requested)) ev.recommendedLayer = "L3";
        else {
            if (l1.available) ev.recommendedLayer = "L1";
            else if (l2.available) ev.recommendedLayer = "L2";
            else if (l3.available) ev.recommendedLayer = "L3";
            else ev.recommendedLayer = null;
        }
        if ("auto".equalsIgnoreCase(requested)) {
            if ("experimental".equals(l1.supportLevel) && !l1.available && l1.blockers.isEmpty()) {
                ev.warnings.add("l1_experimental_requires_allow_experimental");
            }
            if (l2.available && "L2".equals(ev.recommendedLayer) && l1.blockers.isEmpty()) {
                ev.warnings.add("l1_unavailable_fallback_l2");
            }
        }
        return ev;
    }

    /** L2/L3 are tested on Windows and Linux (Maven + Gradle, single or multi-module); macOS is not yet verified. */
    private static boolean isTestedPlatform() {
        if (Util.WINDOWS) return true;
        String os = System.getProperty("os.name", "").toLowerCase();
        return os.indexOf("linux") >= 0;
    }

    public static int bootMinor(String version) {
        if (version == null) return 0;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^\\d+\\.(\\d+)").matcher(version.trim());
        if (m.find()) {
            try { return Integer.parseInt(m.group(1)); } catch (NumberFormatException e) { return 0; }
        }
        return 0;
    }

    public static Map<String, Object> doctorReport(ProjectContext ctx) {
        ctx.detectStatic();
        if (ctx.cpFile.isFile()) {
            ctx.reloadClasspathFromFile();
            // if compiled artifacts exist, prefer compiled main class detection
            ctx.mainClass();
        }
        Evaluation ev = evaluate(ctx);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        boolean anyAvailable = ev.recommendedLayer != null && ev.get(ev.recommendedLayer).available;
        out.put("ok", anyAvailable);
        out.put("status", "doctor");
        out.put("project", ctx.cfg.describe());
        out.put("stateDir", ctx.stateDir.getAbsolutePath());
        out.putAll(ev.toMap());
        if (!anyAvailable) {
            out.put("error", ev.recommendedLayer == null
                    ? "no available layer (see layers blockers)"
                    : "layer " + ev.recommendedLayer + " is not available: " + ev.get(ev.recommendedLayer).blockers);
        }
        return out;
    }
}
