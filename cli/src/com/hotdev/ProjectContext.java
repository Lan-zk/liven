package com.hotdev;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Resolved project + toolchain + state context. */
public final class ProjectContext {
    public final ProjectConfig cfg;
    public final File stateDir;
    public final File publishDir;
    public final File sessionFile;
    public final File lockFile;
    public final File appLog;
    public final File appErrLog;
    public final File hsaLog;
    public final File cpFile;
    public final File agentConfigFile;
    public final File agentHandshakeFile;
    public final File initGradleFile;

    private String buildTool;
    public String springBootVersion;
    public int springBootMajor;
    public List<String> classRoots = new ArrayList<String>();
    public List<String> classpathEntries = new ArrayList<String>();
    private JavaInfo projectJava;
    private JavaInfo standardRuntimeJava;
    private JavaInfo jbrJava;
    private String jbrHome;
    private String hsaJar;
    private String detectedMainClass;
    private boolean detectedMainFromCompiled;
    private int propertiesPort;
    private String propertiesContextPath;

    public ProjectContext(ProjectConfig cfg) {
        this.cfg = cfg;
        String key = Util.projectKey(cfg.projectRoot, cfg.moduleRel);
        this.stateDir = new File(Util.hotdevHome().toFile(), "projects/" + key);
        this.publishDir = new File(stateDir, "publish");
        this.sessionFile = new File(stateDir, "session.json");
        this.lockFile = new File(stateDir, "lock");
        this.appLog = new File(stateDir, "app.log");
        this.appErrLog = new File(stateDir, "app.err.log");
        this.hsaLog = new File(stateDir, "hotswap-agent.log");
        this.cpFile = new File(stateDir, "cp.txt");
        this.agentConfigFile = new File(stateDir, "agent-config.properties");
        this.agentHandshakeFile = new File(stateDir, "agent-handshake.properties");
        this.initGradleFile = new File(stateDir, "hotdev.init.gradle");
    }

    public void ensureStateDir() {
        if (!stateDir.exists() && !stateDir.mkdirs()) {
            throw new HotdevException(5, "Cannot create state directory " + stateDir);
        }
    }

    public File moduleDir() {
        return cfg.moduleDir;
    }

    public String detectBuildTool() {
        if (buildTool != null) return buildTool;
        if (new File(cfg.moduleDir, "pom.xml").isFile()) buildTool = "maven";
        else if (new File(cfg.moduleDir, "build.gradle").isFile() || new File(cfg.moduleDir, "build.gradle.kts").isFile()) buildTool = "gradle";
        else buildTool = "none";
        return buildTool;
    }

    /** Lightweight detection used by doctor (does not run build). */
    public void detectStatic() {
        detectBuildTool();
        readApplicationProperties();
        detectedMainClass = findMainClass(false);
        // Boot version may come from an external parent BOM visible only on the resolved classpath.
        String fromBuild = detectBootVersionFromBuildFile();
        if (fromBuild != null) springBootVersion = fromBuild;
        else if (springBootVersion == null) reloadClasspathFromFile();
        springBootMajor = majorOf(springBootVersion);
        resolveJavaInfo();
    }

    private void readApplicationProperties() {
        File res = new File(cfg.moduleDir, "src/main/resources");
        File props = new File(res, "application.properties");
        if (props.isFile()) {
            try {
                Properties p = new Properties();
                InputStream in = Files.newInputStream(props.toPath());
                try { p.load(in); } finally { in.close(); }
                String port = p.getProperty("server.port");
                if (port != null) {
                    try { propertiesPort = Integer.parseInt(port.trim()); } catch (NumberFormatException ignored) {}
                }
                String cp = p.getProperty("server.servlet.context-path");
                if (cp == null) cp = p.getProperty("server.context-path");
                if (cp != null) propertiesContextPath = cp.trim();
            } catch (Exception ignored) {}
        }
        File yml = new File(res, "application.yml");
        if (!yml.isFile()) yml = new File(res, "application.yaml");
        if (yml.isFile()) {
            try {
                String t = Util.readText(yml);
                Matcher m = Pattern.compile("(?m)^\\s*port:\\s*(\\d+)\\s*$").matcher(t);
                if (m.find() && propertiesPort == 0) propertiesPort = Integer.parseInt(m.group(1));
                Matcher c = Pattern.compile("(?m)^\\s*context-path:\\s*['\"]?([^'\"\\r\\n]+)['\"]?\\s*$").matcher(t);
                if (c.find() && propertiesContextPath == null) propertiesContextPath = c.group(1).trim();
            } catch (Exception ignored) {}
        }
    }

    private String detectBootVersionFromBuildFile() {
        try {
            File pom = new File(cfg.moduleDir, "pom.xml");
            if (pom.isFile()) {
                String v = bootVersionFromPom(Util.readText(pom));
                if (v != null) return v;
            }
            File rootPom = new File(cfg.projectRoot, "pom.xml");
            if (rootPom.isFile() && !rootPom.equals(pom)) {
                String v = bootVersionFromPom(Util.readText(rootPom));
                if (v != null) return v;
            }
            File g = new File(cfg.moduleDir, "build.gradle");
            if (!g.isFile()) g = new File(cfg.moduleDir, "build.gradle.kts");
            if (g.isFile()) {
                String t = Util.readText(g);
                Matcher m = Pattern.compile("org\\.springframework\\.boot[^\\n]*?(?:version\\s*['\"]([^'\"]+)['\"]|id\\s*['\"]org\\.springframework\\.boot['\"]\\s*version\\s*['\"]([^'\"]+)['\"])").matcher(t);
                if (m.find()) return m.group(1) != null ? m.group(1) : m.group(2);
                m = Pattern.compile("spring-boot-dependencies:([0-9][^'\"\\s)]*)").matcher(t);
                if (m.find()) return m.group(1);
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static String bootVersionFromPom(String t) {
        if (t == null) return null;
        Matcher m = Pattern.compile("(?s)<artifactId>spring-boot-dependencies</artifactId>\\s*<version>([^<]+)</version>").matcher(t);
        if (m.find()) return m.group(1).trim();
        m = Pattern.compile("(?s)<parent>.*?<artifactId>spring-boot-starter-parent</artifactId>\\s*<version>([^<]+)</version>").matcher(t);
        if (m.find()) return m.group(1).trim();
        m = Pattern.compile("(?s)<artifactId>spring-boot-starter-parent</artifactId>\\s*<version>([^<]+)</version>").matcher(t);
        if (m.find()) return m.group(1).trim();
        return null;
    }

    private void detectBootVersionFromClasspath() {
        for (String e : classpathEntries) {
            String n = new File(e).getName();
            Matcher m = Pattern.compile("^spring-boot-(\\d[^/\\\\]*)\\.jar$").matcher(n);
            if (m.matches()) {
                springBootVersion = m.group(1);
                springBootMajor = majorOf(springBootVersion);
                return;
            }
        }
    }

    private static int majorOf(String version) {
        if (version == null) return 0;
        Matcher m = Pattern.compile("^(\\d+)(?:\\.(\\d+))?").matcher(version.trim());
        if (!m.find()) return 0;
        try {
            int a = Integer.parseInt(m.group(1));
            if (a == 1 && m.group(2) != null) return Integer.parseInt(m.group(2));
            return a;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    public String mainClass() {
        if (cfg.mainClass != null && !cfg.mainClass.isEmpty()) return cfg.mainClass;
        if (detectedMainClass == null) detectedMainClass = findMainClass(true);
        return detectedMainClass;
    }

    private String findMainClass(boolean allowCompiled) {
        if (allowCompiled) {
            for (String root : defaultClassRootCandidates()) {
                File dir = new File(root);
                if (!dir.isDirectory()) continue;
                String sb = null;
                String plain = null;
                for (File f : Util.listFilesRecursive(dir)) {
                    if (!f.getName().endsWith(".class")) continue;
                    try {
                        ClassFile cf = ClassFile.parse(Util.readBytes(f));
                        if (cf.hasMainMethod) {
                            if (cf.hasSpringBootApplication) { sb = cf.binaryName(); break; }
                            if (plain == null) plain = cf.binaryName();
                        }
                    } catch (Exception ignored) {}
                }
                if (sb != null) { detectedMainFromCompiled = true; return sb; }
                if (plain != null) { detectedMainFromCompiled = true; return plain; }
            }
        }
        // source scan
        File srcRoot = new File(cfg.moduleDir, "src/main/java");
        if (srcRoot.isDirectory()) {
            String spring = null;
            String plain = null;
            for (File f : Util.listFilesRecursive(srcRoot)) {
                if (!f.getName().endsWith(".java")) continue;
                try {
                    String t = Util.readText(f);
                    String cls = simpleClassName(f.getName());
                    Matcher pm = Pattern.compile("(?m)^\\s*package\\s+([\\w.]+)\\s*;").matcher(t);
                    String pkg = pm.find() ? pm.group(1) : "";
                    if (t.contains("@SpringBootApplication") || t.contains("@SpringBootConfiguration")) {
                        spring = pkg.isEmpty() ? cls : pkg + "." + cls;
                        break;
                    }
                    if (plain == null && Pattern.compile("public\\s+static\\s+void\\s+main\\s*\\(").matcher(t).find()) {
                        plain = pkg.isEmpty() ? cls : pkg + "." + cls;
                    }
                } catch (Exception ignored) {}
            }
            if (spring != null) return spring;
            if (plain != null) return plain;
        }
        return null;
    }

    private static String simpleClassName(String fileName) {
        String n = fileName;
        int dot = n.lastIndexOf('.');
        if (dot > 0) n = n.substring(0, dot);
        return n;
    }

    public boolean mainClassFromCompiled() {
        return detectedMainFromCompiled;
    }

    public int port() {
        if (cfg.port > 0) return cfg.port;
        return propertiesPort;
    }

    public String contextPath() {
        if (cfg.contextPath != null) return cfg.contextPath;
        return propertiesContextPath == null ? "" : propertiesContextPath;
    }

    private List<String> defaultClassRootCandidates() {
        List<String> out = new ArrayList<String>();
        if (!cfg.classRoots.isEmpty()) {
            for (String s : cfg.classRoots) out.add(new File(s).isAbsolute() ? s : new File(cfg.moduleDir, s).getAbsolutePath());
            return out;
        }
        if ("maven".equals(detectBuildTool())) {
            if (!cfg.moduleRel.isEmpty()) {
                out.addAll(mavenReactorClassRoots());
            } else {
                out.add(new File(cfg.moduleDir, "target/classes").getAbsolutePath());
            }
        } else {
            out.add(new File(cfg.moduleDir, "build/classes/java/main").getAbsolutePath());
            out.add(new File(cfg.moduleDir, "build/classes/kotlin/main").getAbsolutePath());
            out.add(new File(cfg.moduleDir, "build/resources/main").getAbsolutePath());
        }
        return out;
    }

    // ---------------- Java / toolchain ----------------

    public static final class JavaInfo {
        public String home;
        public String exe;
        public String version = "";
        public int major;
        public boolean isJbr;
        public boolean enhancedRedefinition;
        public String versionOutput = "";
    }

    public static File javaExe(File home) {
        if (home == null) return null;
        File f = new File(home, "bin/java" + (Util.WINDOWS ? ".exe" : ""));
        return f.isFile() ? f : null;
    }

    public File defaultJavaHome() {
        if (cfg.javaHome != null && !cfg.javaHome.isEmpty()) {
            File f = new File(cfg.javaHome);
            if (f.isDirectory()) return f;
        }
        String jh = Util.env("JAVA_HOME");
        if (jh != null && !jh.isEmpty()) {
            File f = new File(jh);
            if (f.isDirectory()) return f;
        }
        String w = Util.which("java");
        if (w != null) {
            File exe = new File(w);
            File bin = exe.getParentFile();
            if (bin != null && bin.getParentFile() != null) return bin.getParentFile();
        }
        return null;
    }

    public JavaInfo inspectJava(File javaHomeOrExe) {
        JavaInfo info = new JavaInfo();
        File exe = null;
        if (javaHomeOrExe == null) return info;
        if (javaHomeOrExe.isFile()) {
            exe = javaHomeOrExe;
            File bin = exe.getParentFile();
            info.home = bin != null && bin.getParentFile() != null ? bin.getParentFile().getAbsolutePath() : null;
        } else {
            info.home = javaHomeOrExe.getAbsolutePath();
            exe = javaExe(javaHomeOrExe);
        }
        if (exe == null || !exe.isFile()) return info;
        info.exe = exe.getAbsolutePath();
        Util.CommandResult r = Util.run(Arrays.asList(info.exe, "-version"), null, null, 15000);
        String out = r.output();
        info.versionOutput = out;
        Matcher m = Pattern.compile("version\\s+\"([^\"]+)\"").matcher(out);
        if (m.find()) info.version = m.group(1);
        info.major = majorOf(info.version);
        if (info.major == 0) {
            // e.g. "openjdk 21.0.2" without quotes
            Matcher m2 = Pattern.compile("(?:openjdk|java)\\s+(\\d[\\w.+-]*)").matcher(out.toLowerCase());
            if (m2.find()) {
                info.version = m2.group(1);
                info.major = majorOf(info.version);
            }
        }
        info.isJbr = out.contains("JBR") || out.contains("JetBrains");
        if (info.isJbr) {
            Util.CommandResult e = Util.run(Arrays.asList(info.exe, "-XX:+AllowEnhancedClassRedefinition", "-version"), null, null, 15000);
            String eo = e.output();
            info.enhancedRedefinition = e.exit == 0 && !eo.contains("Unrecognized") && !eo.contains("Unrecognized VM option");
            if (!info.enhancedRedefinition && e.exit == 0) info.enhancedRedefinition = true;
        }
        return info;
    }

    public JavaInfo resolveJavaInfo() {
        if (projectJava == null) projectJava = inspectJava(defaultJavaHome());
        return projectJava;
    }

    public JavaInfo projectJava() {
        return resolveJavaInfo();
    }

    private JavaInfo buildJava;

    /** JDK used for Maven/Gradle compilation; defaults to the runtime JDK. */
    public JavaInfo buildJava() {
        if (buildJava == null) {
            if (cfg.buildJavaHome != null && !cfg.buildJavaHome.isEmpty()) {
                buildJava = inspectJava(new File(cfg.buildJavaHome));
            } else {
                buildJava = projectJava();
            }
        }
        return buildJava;
    }

    public JavaInfo standardRuntimeJava() {
        if (standardRuntimeJava == null) {
            File home = defaultJavaHome();
            if (home != null) standardRuntimeJava = inspectJava(home);
            else {
                String w = Util.which("java");
                if (w != null) standardRuntimeJava = inspectJava(new File(w));
                else standardRuntimeJava = new JavaInfo();
            }
        }
        return standardRuntimeJava;
    }

    public String resolveJbrHome() {
        if (jbrHome != null) return jbrHome;
        String candidate = null;
        if (cfg.jbrHome != null && !cfg.jbrHome.isEmpty()) candidate = cfg.jbrHome;
        if (candidate == null) candidate = Util.env("HOTDEV_JBR_HOME");
        if (candidate == null) {
            String major = cfg.jbrMajor;
            if (major == null || major.isEmpty()) {
                JavaInfo ji = projectJava();
                major = ji.major > 0 ? String.valueOf(ji.major) : "21";
            }
            File managed = new File(Util.hotdevHome().toFile(), "tools/jbr/" + major);
            candidate = resolveManagedToolDir(managed).getAbsolutePath();
        }
        if (candidate != null) {
            File f = new File(candidate);
            if (javaExe(f) != null) jbrHome = f.getAbsolutePath();
            else jbrHome = "";
        } else {
            jbrHome = "";
        }
        return jbrHome;
    }

    private static File resolveManagedToolDir(File dir) {
        File ptr = new File(dir, "path.txt");
        if (ptr.isFile()) {
            try {
                String p = Util.readText(ptr).trim();
                if (!p.isEmpty() && new File(p).isDirectory()) return new File(p);
            } catch (IOException ignored) {}
        }
        return dir;
    }

    public JavaInfo jbrJava() {
        if (jbrJava == null) {
            String home = resolveJbrHome();
            if (!home.isEmpty()) jbrJava = inspectJava(new File(home));
            else jbrJava = new JavaInfo();
        }
        return jbrJava;
    }

    public String resolveHsaJar() {
        if (hsaJar != null) return hsaJar;
        List<String> candidates = new ArrayList<String>();
        if (cfg.hsaJar != null && !cfg.hsaJar.isEmpty()) candidates.add(cfg.hsaJar);
        String env = Util.env("HOTDEV_HSA_JAR");
        if (env != null && !env.isEmpty()) candidates.add(env);
        candidates.add(new File(Util.hotdevHome().toFile(), "tools/hsa/" + cfg.hsaVersion + "/hotswap-agent.jar").getAbsolutePath());
        String jh = resolveJbrHome();
        if (!jh.isEmpty()) candidates.add(new File(jh, "lib/hotswap/hotswap-agent.jar").getAbsolutePath());
        for (String c : candidates) {
            File f = new File(c);
            if (f.isFile()) {
                hsaJar = f.getAbsolutePath();
                return hsaJar;
            }
        }
        hsaJar = "";
        return hsaJar;
    }

    public String hsaVersion() {
        String jar = resolveHsaJar();
        if (jar.isEmpty()) return "";
        try {
            JarFile jf = new JarFile(jar);
            try {
                Manifest mf = jf.getManifest();
                if (mf != null) {
                    String v = mf.getMainAttributes().getValue("Implementation-Version");
                    if (v != null && !v.isEmpty()) return v.trim();
                }
            } finally {
                jf.close();
            }
        } catch (Exception ignored) {}
        Matcher m = Pattern.compile("hotswap-agent[^/\\\\]*?(\\d+\\.\\d+\\.\\d+)").matcher(new File(jar).getName());
        return m.find() ? m.group(1) : "";
    }

    // ---------------- build / classpath ----------------

    public static final class BuildResult {
        public boolean ok;
        public int exit;
        public String output = "";
        public String command = "";
        public long ms;
        public String reason = "";
    }

    public String resolveMavenExecutable() {
        if (cfg.mavenExecutable != null && !cfg.mavenExecutable.isEmpty()) {
            String w = Util.which(cfg.mavenExecutable);
            return w != null ? w : cfg.mavenExecutable;
        }
        String mh = Util.env("MAVEN_HOME");
        if (mh == null) mh = Util.env("M2_HOME");
        if (mh != null) {
            File f = new File(mh, "bin/mvn" + (Util.WINDOWS ? ".cmd" : ""));
            if (f.isFile()) return f.getAbsolutePath();
        }
        String w = Util.which(Util.WINDOWS ? "mvn.cmd" : "mvn");
        if (w == null) w = Util.which("mvn");
        return w;
    }

    public String resolveGradleExecutable() {
        if (cfg.gradleExecutable != null && !cfg.gradleExecutable.isEmpty()) {
            String w = Util.which(cfg.gradleExecutable);
            return w != null ? w : cfg.gradleExecutable;
        }
        String wrapper = Util.WINDOWS ? "gradlew.bat" : "gradlew";
        File f = new File(cfg.moduleDir, wrapper);
        if (!f.isFile()) f = new File(cfg.projectRoot, wrapper);
        if (f.isFile()) return f.getAbsolutePath();
        return Util.which("gradle");
    }

    private String mavenArtifactId(File pom) {
        try {
            String t = Util.readText(pom);
            // Ignore the <parent> block: its artifactId is the parent, not this module.
            t = t.replaceAll("(?s)<parent>.*?</parent>", "");
            Matcher m = Pattern.compile("<artifactId>([^<]+)</artifactId>").matcher(t);
            if (m.find()) return m.group(1).trim();
        } catch (Exception ignored) {}
        return null;
    }

    public BuildResult build(boolean needClasspath) {
        ensureStateDir();
        String tool = detectBuildTool();
        BuildResult res = new BuildResult();
        if ("maven".equals(tool)) return buildMaven(needClasspath, res);
        if ("gradle".equals(tool)) return buildGradle(needClasspath, res);
        res.ok = false;
        res.reason = "no_build_tool";
        res.output = "No pom.xml or build.gradle/build.gradle.kts found in " + cfg.moduleDir;
        return res;
    }

    private BuildResult buildMaven(boolean needClasspath, BuildResult res) {
        String mvn = resolveMavenExecutable();
        if (mvn == null) {
            res.ok = false;
            res.reason = "mvn_not_found";
            res.output = "Maven executable not found (config mavenExecutable / MAVEN_HOME / PATH)";
            return res;
        }
        File pom = new File(cfg.moduleDir, "pom.xml");
        if (!pom.isFile()) {
            res.reason = "pom_not_found";
            res.output = "pom.xml not found: " + pom;
            return res;
        }
        List<String> cmd = new ArrayList<String>();
        boolean multi = !cfg.moduleRel.isEmpty() && new File(cfg.projectRoot, "pom.xml").isFile();
        String outFile = cpFile.getAbsolutePath();
        File f = pom;
        if (multi) {
            f = new File(cfg.projectRoot, "pom.xml");
            String aid = mavenArtifactId(pom);
            String patternFile = new File(stateDir, "cp-${project.artifactId}.txt").getAbsolutePath();
            outFile = patternFile;
            cmd.add(mvn);
            cmd.add("-q");
            cmd.add("-DskipTests");
            cmd.addAll(cfg.mavenArgs);
            cmd.add("-f");
            cmd.add(f.getAbsolutePath());
            cmd.add("-pl");
            cmd.add(cfg.moduleRel);
            cmd.add("-am");
            cmd.add("compile");
            if (needClasspath) {
                cmd.add("org.apache.maven.plugins:maven-dependency-plugin:3.6.0:build-classpath");
                cmd.add("-DincludeScope=runtime");
                cmd.add("-Dmdep.outputFile=" + outFile);
            }
            // remember artifact id for output resolution
            res.reason = "artifactId=" + (aid == null ? "" : aid);
        } else {
            cmd.add(mvn);
            cmd.add("-q");
            cmd.add("-DskipTests");
            cmd.addAll(cfg.mavenArgs);
            cmd.add("-f");
            cmd.add(f.getAbsolutePath());
            cmd.add("compile");
            if (needClasspath) {
                cmd.add("org.apache.maven.plugins:maven-dependency-plugin:3.6.0:build-classpath");
                cmd.add("-DincludeScope=runtime");
                cmd.add("-Dmdep.outputFile=" + outFile);
            }
        }
        Map<String, String> env = new LinkedHashMap<String, String>();
        JavaInfo ji = buildJava();
        if (ji.home != null && new File(ji.home).isDirectory()) env.put("JAVA_HOME", ji.home);
        res.command = Util.commandLine(cmd);
        Util.CommandResult r = Util.runWithShellIfNeeded(cmd, cfg.moduleDir, env, 600000);
        res.exit = r.exit;
        res.ms = r.ms;
        res.output = Util.truncate(r.output(), 8000);
        if (r.exit != 0) {
            res.ok = false;
            res.reason = "maven_failed";
            return res;
        }
        if (needClasspath) {
            File chosen = cpFile;
            if (multi) {
                String aid = res.reason.substring("artifactId=".length());
                File c1 = new File(stateDir, "cp-" + aid + ".txt");
                File c2 = new File(stateDir, "cp-${project.artifactId}.txt");
                File c3 = new File(stateDir, "cp.txt");
                if (c1.isFile() && c1.length() > 0) chosen = c1;
                else if (c2.isFile() && c2.length() > 0) chosen = c2;
                else if (c3.isFile() && c3.length() > 0) chosen = c3;
                if (chosen != cpFile) {
                    try {
                        byte[] b = Util.readBytes(chosen);
                        Util.writeBytes(cpFile, b);
                    } catch (IOException e) {
                        res.ok = false; res.reason = "classpath_read_failed"; res.output = e.toString(); return res;
                    }
                }
            }
            if (!cpFile.isFile() || cpFile.length() == 0) {
                res.ok = false;
                res.reason = "classpath_not_generated";
                res.output = "dependency:build-classpath did not produce " + cpFile + "\n" + res.output;
                return res;
            }
            try {
                String cpText = Util.readText(cpFile).trim();
                classpathEntries = splitClasspath(cpText);
                if (multi) addReactorClassRoots();
            } catch (IOException e) {
                res.ok = false; res.reason = "classpath_read_failed"; res.output = e.toString(); return res;
            }
            res.reason = "";
        }
        refreshClassRoots();
        detectBootVersionFromClasspath();
        res.ok = true;
        return res;
    }

    /** Module's own target/classes first, then sibling reactor modules' target/classes. */
    private List<String> mavenReactorClassRoots() {
        List<String> out = new ArrayList<String>();
        File own = new File(cfg.moduleDir, "target/classes");
        out.add(own.getAbsolutePath());
        File[] kids = cfg.projectRoot.listFiles();
        if (kids != null) {
            java.util.Arrays.sort(kids, new java.util.Comparator<File>() {
                public int compare(File a, File b) { return a.getName().compareTo(b.getName()); }
            });
            for (File k : kids) {
                if (!k.isDirectory()) continue;
                if (k.equals(cfg.moduleDir)) continue;
                if (!new File(k, "pom.xml").isFile()) continue;
                File tc = new File(k, "target/classes");
                if (tc.isDirectory()) {
                    String p = tc.getAbsolutePath();
                    if (!out.contains(p)) out.add(p);
                }
            }
        }
        return out;
    }

    private void addReactorClassRoots() {
        // Add sibling module target/classes so reactor output is preferred over stale jars.
        File root = cfg.projectRoot;
        File[] kids = root.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            File tc = new File(k, "target/classes");
            if (tc.isDirectory()) {
                String p = tc.getAbsolutePath();
                if (!classpathEntries.contains(p)) classpathEntries.add(p);
            }
        }
    }

    private BuildResult buildGradle(boolean needClasspath, BuildResult res) {
        String gradle = resolveGradleExecutable();
        if (gradle == null) {
            res.ok = false;
            res.reason = "gradle_not_found";
            res.output = "Gradle executable/wrapper not found";
            return res;
        }
        List<String> cmd = new ArrayList<String>();
        cmd.add(gradle);
        cmd.add("-q");
        cmd.addAll(cfg.gradleArgs);
        File init = initGradleFile;
        try {
            Util.writeText(init,
                    "allprojects {\n" +
                    "  tasks.register('hotdevPrintClasspath') {\n" +
                    "    doLast {\n" +
                    "      def cp = ''\n" +
                    "      try { cp = sourceSets.main.runtimeClasspath.files.collect { it.absolutePath }.join(File.pathSeparator) } catch (Throwable t) { }\n" +
                    "      println('HOTDEV_CLASSPATH=' + cp)\n" +
                    "    }\n" +
                    "  }\n" +
                    "}\n");
        } catch (IOException e) {
            res.ok = false; res.reason = "init_script_failed"; res.output = e.toString(); return res;
        }
        cmd.add("--init-script");
        cmd.add(init.getAbsolutePath());
        cmd.add("classes");
        if (needClasspath) cmd.add("hotdevPrintClasspath");
        Map<String, String> env = new LinkedHashMap<String, String>();
        JavaInfo ji = buildJava();
        if (ji.home != null && new File(ji.home).isDirectory()) env.put("JAVA_HOME", ji.home);
        res.command = Util.commandLine(cmd);
        Util.CommandResult r = Util.runWithShellIfNeeded(cmd, cfg.moduleDir, env, 600000);
        res.exit = r.exit;
        res.ms = r.ms;
        res.output = Util.truncate(r.output(), 8000);
        if (r.exit != 0) {
            res.ok = false;
            res.reason = "gradle_failed";
            return res;
        }
        if (needClasspath) {
            String found = null;
            for (String line : Util.splitLines(r.output())) {
                if (line.startsWith("HOTDEV_CLASSPATH=")) found = line.substring("HOTDEV_CLASSPATH=".length()).trim();
            }
            if (found == null) {
                res.ok = false; res.reason = "classpath_not_generated";
                res.output = "Gradle did not print HOTDEV_CLASSPATH\n" + res.output;
                return res;
            }
            classpathEntries = splitClasspath(found);
        }
        refreshClassRoots();
        detectBootVersionFromClasspath();
        res.ok = true;
        return res;
    }

    private List<String> splitClasspath(String text) {
        List<String> out = new ArrayList<String>();
        if (text == null) return out;
        String sep = File.pathSeparator;
        for (String s : text.split(Pattern.quote(sep))) {
            String t = s.trim();
            if (!t.isEmpty() && !out.contains(t)) out.add(t);
        }
        return out;
    }

    private void refreshClassRoots() {
        List<String> out = new ArrayList<String>();
        if (!cfg.classRoots.isEmpty()) {
            for (String s : cfg.classRoots) {
                File f = new File(s);
                if (!f.isAbsolute()) f = new File(cfg.moduleDir, s);
                if (f.exists() || true) out.add(f.getAbsolutePath());
            }
        } else if ("maven".equals(detectBuildTool())) {
            if (!cfg.moduleRel.isEmpty()) {
                out.addAll(mavenReactorClassRoots());
            } else {
                out.add(new File(cfg.moduleDir, "target/classes").getAbsolutePath());
            }
        } else {
            String[] candidates = {"build/classes/java/main", "build/classes/kotlin/main", "build/resources/main"};
            for (String c : candidates) {
                File f = new File(cfg.moduleDir, c);
                if (f.isDirectory()) out.add(f.getAbsolutePath());
            }
            if (out.isEmpty()) out.add(new File(cfg.moduleDir, "build/classes/java/main").getAbsolutePath());
        }
        classRoots = out;
    }

    public List<String> classRoots() {
        if (classRoots.isEmpty()) refreshClassRoots();
        return classRoots;
    }

    /** Refresh class roots after an external build without re-running static source detection. */
    public void refreshClassRootsForExternal() {
        refreshClassRoots();
    }

    public void reloadClasspathFromFile() {
        if (!cpFile.isFile()) return;
        try {
            classpathEntries = splitClasspath(Util.readText(cpFile));
            detectBootVersionFromClasspath();
        } catch (IOException ignored) {}
    }

    public String runtimeClasspath(String publish) {
        List<String> all = new ArrayList<String>();
        all.add(new File(publish).getAbsolutePath());
        if (classpathEntries.isEmpty()) reloadClasspathFromFile();
        all.addAll(classpathEntries);
        for (String e : cfg.extraClasspath) {
            File f = new File(e);
            if (!f.isAbsolute()) f = new File(cfg.moduleDir, e);
            all.add(f.getAbsolutePath());
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < all.size(); i++) {
            if (i > 0) sb.append(File.pathSeparator);
            sb.append(all.get(i));
        }
        return sb.toString();
    }

    public static List<String> reactorModuleRoots(ProjectConfig cfg) {
        List<String> out = new ArrayList<String>();
        if ("maven".equals(new ProjectContext(cfg).detectBuildTool()) && !cfg.moduleRel.isEmpty()) {
            File root = cfg.projectRoot;
            File[] kids = root.listFiles();
            if (kids != null) {
                for (File k : kids) {
                    if (new File(k, "pom.xml").isFile() && new File(k, "target/classes").isDirectory()) {
                        out.add(new File(k, "target/classes").getAbsolutePath());
                    }
                }
            }
        }
        return out;
    }
}
