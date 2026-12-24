package com.liven;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Util {
    private Util() {}

    public static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase().contains("win");
    public static final boolean MAC = System.getProperty("os.name", "").toLowerCase().contains("mac");
    public static final String NL = System.getProperty("line.separator", "\n");

    public static String homeDir() {
        String h = System.getenv("LIVEN_HOME");
        if (h != null && !h.trim().isEmpty()) return h.trim();
        String userHome = System.getProperty("user.home");
        return Paths.get(userHome, ".liven").toString();
    }

    public static Path livenHome() {
        return Paths.get(homeDir()).toAbsolutePath().normalize();
    }

    public static String env(String name) {
        String v = System.getenv(name);
        return v == null ? null : v.trim();
    }

    public static String getSysProp(String name, String def) {
        String v = System.getProperty(name);
        return v == null ? def : v;
    }

    public static String escapeJson(String s) {
        return Json.stringify(s);
    }

    public static byte[] readBytes(File f) throws IOException {
        FileInputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(f.length(), 16 * 1024 * 1024));
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
            return out.toByteArray();
        } finally {
            in.close();
        }
    }

    public static String readText(File f) throws IOException {
        return new String(readBytes(f), StandardCharsets.UTF_8);
    }

    public static void writeText(File f, String s) throws IOException {
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        FileOutputStream out = new FileOutputStream(f);
        try {
            out.write(s.getBytes(StandardCharsets.UTF_8));
        } finally {
            out.close();
        }
    }

    public static void writeBytes(File f, byte[] b) throws IOException {
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        FileOutputStream out = new FileOutputStream(f);
        try {
            out.write(b);
        } finally {
            out.close();
        }
    }

    public static void writeTextAtomic(File f, String s) throws IOException {
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp." + System.nanoTime());
        writeText(tmp, s);
        try {
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        tmp.delete();
    }

    public static String sha1Hex(String s) {
        return hex(digest("SHA-1", s.getBytes(StandardCharsets.UTF_8)));
    }

    public static String sha256Hex(byte[] b) {
        return hex(digest("SHA-256", b));
    }

    public static String sha256Hex(File f) throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IOException(e);
        }
        FileInputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) md.update(buf, 0, n);
        } finally {
            in.close();
        }
        return hex(md.digest());
    }

    private static byte[] digest(String alg, byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance(alg);
            return md.digest(data);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(Character.forDigit((x >>> 4) & 0xf, 16));
            sb.append(Character.forDigit(x & 0xf, 16));
        }
        return sb.toString();
    }

    public static String fileSha(File f) {
        try {
            return sha256Hex(f);
        } catch (IOException e) {
            return "ERR:" + e.getMessage();
        }
    }

    public static List<File> listFilesRecursive(File root) {
        List<File> out = new ArrayList<File>();
        if (root == null || !root.isDirectory()) return out;
        collect(root, out);
        return out;
    }

    private static void collect(File dir, List<File> out) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k.isDirectory()) collect(k, out);
            else out.add(k);
        }
    }

    public static String relative(File root, File f) {
        String r = root.getAbsolutePath();
        String a = f.getAbsolutePath();
        if (a.startsWith(r)) {
            String rel = a.substring(r.length());
            while (rel.startsWith(File.separator) || rel.startsWith("/") || rel.startsWith("\\")) rel = rel.substring(1);
            return rel.replace('\\', '/');
        }
        return f.getName();
    }

    public static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRecursive(k);
        }
        f.delete();
    }

    public static String truncate(String s, int max) {
        if (s == null) return "";
        if (s.length() <= max) return s;
        return s.substring(0, max) + "\n...[truncated]";
    }

    public static String readFileFrom(File f, long offset) {
        try {
            if (!f.exists()) return "";
            byte[] all = readBytes(f);
            int start = (int) Math.max(0, Math.min(offset, all.length));
            return new String(all, start, all.length - start, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    public static long fileLength(File f) {
        return f == null || !f.exists() ? 0 : f.length();
    }

    public static String joinPath(String a, String b) {
        return Paths.get(a, b).toString();
    }

    public static String canonicalPath(File f) {
        try {
            return f.getCanonicalPath();
        } catch (IOException e) {
            return f.getAbsolutePath();
        }
    }

    public static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    public static String quoteArg(String a) {
        if (a == null) return "\"\"";
        if (!WINDOWS) {
            if (a.matches("[A-Za-z0-9_./:=@%+,-]+")) return a;
            return "'" + a.replace("'", "'\\''") + "'";
        }
        boolean need = a.isEmpty() || a.matches(".*[\\s\"&<>|^].*");
        if (!need) return a;
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < a.length(); i++) {
            char c = a.charAt(i);
            if (c == '"') sb.append("\\\"");
            else if (c == '\\' && i + 1 < a.length() && a.charAt(i + 1) == '"') sb.append("\\\\");
            else sb.append(c);
        }
        sb.append('"');
        return sb.toString();
    }

    public static String commandLine(List<String> cmd) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cmd.size(); i++) {
            if (i > 0) sb.append(' ');
            sb.append(quoteArg(cmd.get(i)));
        }
        return sb.toString();
    }

    public static CommandResult run(List<String> cmd, File cwd, Map<String, String> env, long timeoutMs) {
        long start = System.currentTimeMillis();
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (cwd != null) pb.directory(cwd);
            if (env != null) {
                Map<String, String> penv = pb.environment();
                for (Map.Entry<String, String> e : env.entrySet()) {
                    if (e.getValue() == null) penv.remove(e.getKey());
                    else penv.put(e.getKey(), e.getValue());
                }
            }
            final Process p = pb.start();
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            final ByteArrayOutputStream err = new ByteArrayOutputStream();
            Thread t1 = drain(p.getInputStream(), out);
            Thread t2 = drain(p.getErrorStream(), err);
            boolean finished;
            if (timeoutMs <= 0) {
                p.waitFor();
                finished = true;
            } else {
                // waitFor(timeout) avoids spinning on negative Windows exit codes (e.g. -1).
                finished = p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (!finished) {
                    try { p.destroy(); } catch (Throwable ignored) {}
                    try { p.destroyForcibly(); } catch (Throwable ignored) {}
                }
            }
            t1.join(2000);
            t2.join(2000);
            String o = new String(out.toByteArray(), StandardCharsets.UTF_8);
            String e = new String(err.toByteArray(), StandardCharsets.UTF_8);
            int code = -1;
            if (finished) {
                try { code = p.exitValue(); } catch (IllegalThreadStateException ignored) {}
            }
            return new CommandResult(code, o, e, System.currentTimeMillis() - start, commandLine(cmd), finished);
        } catch (Exception e) {
            return new CommandResult(-1, "", e.toString(), System.currentTimeMillis() - start, commandLine(cmd), true);
        }
    }

    private static Thread drain(final InputStream in, final ByteArrayOutputStream out) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                byte[] buf = new byte[8192];
                try {
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        synchronized (out) { out.write(buf, 0, n); }
                    }
                } catch (IOException ignored) {
                } finally {
                    try { in.close(); } catch (IOException ignored) {}
                }
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** On Windows, .cmd/.bat scripts must go through cmd.exe. */
    public static CommandResult runWithShellIfNeeded(List<String> cmd, File cwd, Map<String, String> env, long timeoutMs) {
        if (WINDOWS && cmd != null && !cmd.isEmpty()) {
            String exe = cmd.get(0).toLowerCase();
            if (exe.endsWith(".cmd") || exe.endsWith(".bat")) {
                List<String> wrapped = new ArrayList<String>();
                wrapped.add("cmd.exe");
                wrapped.add("/c");
                wrapped.addAll(cmd);
                return run(wrapped, cwd, env, timeoutMs);
            }
        }
        return run(cmd, cwd, env, timeoutMs);
    }

    public static String which(String name) {
        if (name == null) return null;
        File direct = new File(name);
        if (direct.isAbsolute() && direct.isFile()) return direct.getPath();
        String path = env("PATH");
        if (path == null) return null;
        String[] exts = WINDOWS ? new String[]{".exe", ".cmd", ".bat", ""} : new String[]{""};
        for (String dir : path.split(Patterns.PATH_SEP)) {
            if (dir.trim().isEmpty()) continue;
            for (String ext : exts) {
                File f = new File(dir.trim(), name + ext);
                if (f.isFile()) return f.getPath();
            }
        }
        return null;
    }

    public static final class Patterns {
        public static final String PATH_SEP = WINDOWS ? ";" : ":";
        public static final String CP_SEP = WINDOWS ? ";" : ":";
    }

    public static final class CommandResult {
        public final int exit;
        public final String stdout;
        public final String stderr;
        public final long ms;
        public final String commandLine;
        public final boolean finished;

        public CommandResult(int exit, String stdout, String stderr, long ms, String commandLine, boolean finished) {
            this.exit = exit;
            this.stdout = stdout == null ? "" : stdout;
            this.stderr = stderr == null ? "" : stderr;
            this.ms = ms;
            this.commandLine = commandLine;
            this.finished = finished;
        }

        public String output() {
            if (stderr.isEmpty()) return stdout;
            if (stdout.isEmpty()) return stderr;
            return stdout + "\n" + stderr;
        }
    }

    /** Build a map from alternating key/value pairs, skipping null values. */
    public static Map<String, String> envMap(String... kv) {
        Map<String, String> m = new LinkedHashMap<String, String>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            if (kv[i + 1] != null) m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    /** Stable SHA-1 based key for project/module state directory. */
    public static String projectKey(File projectRoot, String moduleRel) {
        String key = canonicalPath(projectRoot) + "::" + (moduleRel == null ? "" : moduleRel.replace('\\', '/'));
        return sha1Hex(key).substring(0, 16);
    }

    public static List<String> splitLines(String s) {
        List<String> out = new ArrayList<String>();
        if (s == null) return out;
        for (String line : s.split("\\r?\\n")) out.add(line);
        return out;
    }

    public static String stackTrace(Throwable t) {
        java.io.StringWriter sw = new java.io.StringWriter();
        t.printStackTrace(new java.io.PrintWriter(sw));
        return sw.toString();
    }

    public static <T> List<T> sorted(List<T> in, Comparator<? super T> c) {
        List<T> out = new ArrayList<T>(in);
        out.sort(c);
        return out;
    }

    public static String[] toStringArray(List<String> l) {
        return l.toArray(new String[l.size()]);
    }

    public static byte[] toByteArray(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
        return out.toByteArray();
    }

    public static String charsetOutput(byte[] b) {
        try {
            return new String(b, StandardCharsets.UTF_8);
        } catch (Throwable e) {
            return new String(b, Charset.defaultCharset());
        }
    }

    /** Split a simple command string into tokens, honoring single/double quotes. */
    public static List<String> splitCommand(String s) {
        List<String> out = new ArrayList<String>();
        if (s == null) return out;
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        boolean has = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
                else cur.append(c);
            } else if (c == '\'' || c == '"') {
                quote = c;
                has = true;
            } else if (Character.isWhitespace(c)) {
                if (has || cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                    has = false;
                }
            } else {
                cur.append(c);
            }
        }
        if (has || cur.length() > 0) out.add(cur.toString());
        return out;
    }

    /** Build process command prefix for an executable; POSIX wrapper scripts without +x run via /bin/sh. */
    public static List<String> executableCommand(String exe, String... args) {
        List<String> out = new ArrayList<String>();
        if (exe == null) return out;
        if (!WINDOWS) {
            File f = new File(exe);
            String n = f.getName();
            if (f.isFile() && !f.canExecute() && ("mvnw".equals(n) || "gradlew".equals(n))) {
                out.add("/bin/sh");
            }
        }
        out.add(exe);
        for (String a : args) out.add(a);
        return out;
    }

    /** Normalize a configured command: one token list stays as-is; a single string is split on whitespace/quotes. */
    public static List<String> commandTokens(List<String> configured) {
        List<String> out = new ArrayList<String>();
        if (configured == null) return out;
        if (configured.size() == 1) {
            String only = configured.get(0);
            if (only != null && (only.trim().contains(" ") || only.trim().contains("\t"))) {
                return splitCommand(only);
            }
        }
        for (String s : configured) if (s != null && !s.isEmpty()) out.add(s);
        return out;
    }

    public static final class DownloadResult {
        public final boolean ok;
        public final int code;
        public final byte[] bytes;
        public final String error;
        public final String url;

        DownloadResult(boolean ok, int code, byte[] bytes, String error, String url) {
            this.ok = ok;
            this.code = code;
            this.bytes = bytes == null ? new byte[0] : bytes;
            this.error = error;
            this.url = url;
        }
    }

    /** Fetch an HTTP(S) URL into memory (bounded), used for small tool downloads such as HotSwapAgent. */
    public static DownloadResult httpDownload(String url, int timeoutMs, int maxBytes) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestProperty("User-Agent", "liven/" + Main.VERSION);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                return new DownloadResult(false, code, null, "HTTP " + code, url);
            }
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (out.size() + n > maxBytes) {
                        return new DownloadResult(false, code, null, "download exceeds " + maxBytes + " bytes", url);
                    }
                    out.write(buf, 0, n);
                }
            } finally {
                in.close();
            }
            return new DownloadResult(true, code, out.toByteArray(), null, url);
        } catch (Exception e) {
            return new DownloadResult(false, -1, null, e.toString(), url);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
