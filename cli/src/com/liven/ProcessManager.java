package com.liven;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ProcessManager {
    private ProcessManager() {}

    public static boolean isAlive(long pid) {
        if (pid <= 0) return false;
        Boolean fast = javaProcessAlive(pid);
        if (fast != null) return fast;
        if (Util.WINDOWS) {
            Util.CommandResult r = Util.run(cmd("tasklist", "/FI", "PID eq " + pid, "/NH", "/FO", "CSV"), null, null, 5000);
            if (r.exit != 0) return false;
            String out = r.stdout.trim();
            if (out.isEmpty() || out.contains("No tasks are running") || out.contains("没有运行的任务")) return false;
            // CSV starts with "image","pid",...
            return out.contains("\"" + pid + "\"") || out.contains("," + pid + ",");
        }
        Util.CommandResult r = Util.run(java.util.Arrays.asList("/bin/sh", "-c", "kill -0 " + pid + " 2>/dev/null && echo yes"), null, null, 3000);
        return r.exit == 0 && r.stdout.contains("yes");
    }

    public static String startTime(long pid) {
        if (pid <= 0) return "";
        // Linux：直接读 /proc/<pid>/stat 的 starttime ticks（内核稳定值）。
        // ProcessHandle.Info.startInstant 在 WSL/时钟校准时跨 JVM 进程可能有 1~2 秒抖动，会导致存活会话被误判为已退出。
        if (!Util.WINDOWS && !Util.MAC) {
            String ticks = linuxProcStartTicks(pid);
            if (ticks != null) return "proc:" + ticks;
        }
        String fast = javaProcessStartTime(pid);
        if (fast != null) return fast;
        try {
            if (Util.WINDOWS) {
                Util.CommandResult r = Util.run(cmd("powershell", "-NoProfile", "-Command",
                        "(Get-Process -Id " + pid + " -ErrorAction SilentlyContinue | Select-Object -ExpandProperty StartTime).ToUniversalTime().ToString('yyyyMMddHHmmssfff')"),
                        null, null, 8000);
                String s = r.stdout.trim();
                if (r.exit == 0 && !s.isEmpty() && !s.contains("Exception")) return s;
                return "";
            }
            if (Util.MAC) {
                Util.CommandResult r = Util.run(java.util.Arrays.asList("/bin/sh", "-c", "ps -p " + pid + " -o lstart= 2>/dev/null"), null, null, 3000);
                return r.stdout.trim();
            }
            File stat = new File("/proc/" + pid + "/stat");
            if (stat.isFile()) {
                String s = Util.readText(stat);
                int end = s.lastIndexOf(')');
                if (end > 0) {
                    String[] parts = s.substring(end + 2).split(" ");
                    // after comm: field 3 is state; field 22 is starttime -> index 19 in parts
                    if (parts.length > 19) return parts[19];
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    /** JDK 9+ 的 ProcessHandle 快速存活探测（反射调用以保持 JDK 8 编译兼容）；JDK 8 返回 null 走外部命令回退。 */
    private static Boolean javaProcessAlive(long pid) {
        try {
            Class<?> ph = Class.forName("java.lang.ProcessHandle");
            Class<?> optional = Class.forName("java.util.Optional");
            Object opt = ph.getMethod("of", long.class).invoke(null, pid);
            if (!Boolean.TRUE.equals(optional.getMethod("isPresent").invoke(opt))) return Boolean.FALSE;
            Object handle = optional.getMethod("get").invoke(opt);
            return Boolean.TRUE.equals(ph.getMethod("isAlive").invoke(handle));
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** JDK 9+ 读取进程启动时间（yyyyMMddHHmmssSSS UTC，与 PowerShell 探测格式一致）；JDK 8 返回 null 走回退。 */
    private static String javaProcessStartTime(long pid) {
        try {
            Class<?> ph = Class.forName("java.lang.ProcessHandle");
            Class<?> optional = Class.forName("java.util.Optional");
            Class<?> infoClass = Class.forName("java.lang.ProcessHandle$Info");
            Class<?> instantClass = Class.forName("java.time.Instant");
            Object opt = ph.getMethod("of", long.class).invoke(null, pid);
            if (!Boolean.TRUE.equals(optional.getMethod("isPresent").invoke(opt))) return "";
            Object handle = optional.getMethod("get").invoke(opt);
            Object info = ph.getMethod("info").invoke(handle);
            Object optStart = infoClass.getMethod("startInstant").invoke(info);
            if (optStart == null || !Boolean.TRUE.equals(optional.getMethod("isPresent").invoke(optStart))) return "";
            Object instant = optional.getMethod("get").invoke(optStart);
            long millis = (Long) instantClass.getMethod("toEpochMilli").invoke(instant);
            java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("yyyyMMddHHmmssSSS");
            fmt.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            return fmt.format(new java.util.Date(millis));
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Linux /proc/<pid>/stat 第 22 列 starttime（自启动起的 clock ticks），跨进程读取稳定。 */
    private static String linuxProcStartTicks(long pid) {
        java.io.BufferedReader r = null;
        try {
            r = new java.io.BufferedReader(new java.io.InputStreamReader(
                    new java.io.FileInputStream("/proc/" + pid + "/stat"), "UTF-8"));
            String line = r.readLine();
            if (line == null) return null;
            int close = line.lastIndexOf(')');
            if (close < 0 || close + 2 >= line.length()) return null;
            String[] rest = line.substring(close + 2).trim().split("\\s+");
            // rest[0] = state (field 3), 因此 field 22 starttime 对应 rest[19]
            return rest.length > 19 ? rest[19] : null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (r != null) try { r.close(); } catch (Throwable ignored) {}
        }
    }

    public static boolean aliveWithStart(long pid, String expectedStart) {
        if (!isAlive(pid)) return false;
        if (expectedStart == null || expectedStart.isEmpty()) return true;
        String now = startTime(pid);
        if (now.isEmpty()) return true;
        return expectedStart.equals(now);
    }

    public static boolean killTree(long pid, boolean force) {
        if (pid <= 0) return false;
        if (Util.WINDOWS) {
            List<String> args = new ArrayList<String>();
            args.add("taskkill");
            args.add("/PID");
            args.add(String.valueOf(pid));
            args.add("/T");
            if (force) args.add("/F");
            Util.CommandResult r = Util.run(args, null, null, 10000);
            return r.exit == 0 || !isAlive(pid);
        }
        // POSIX：先收集全部后代（/proc 扫描，无外部依赖），自底向上终止整棵进程树。
        List<Long> targets = new ArrayList<Long>();
        collectDescendants(pid, targets);
        targets.add(pid);
        for (int i = targets.size() - 1; i >= 0; i--) {
            Util.run(java.util.Arrays.asList("kill", force ? "-9" : "-TERM", String.valueOf(targets.get(i))), null, null, 5000);
        }
        if (!force) {
            long deadline = System.currentTimeMillis() + 2000;
            while (System.currentTimeMillis() < deadline) {
                boolean any = false;
                for (Long t : targets) if (isAlive(t)) { any = true; break; }
                if (!any) return true;
                Util.sleep(100);
            }
            for (int i = targets.size() - 1; i >= 0; i--) {
                Util.run(java.util.Arrays.asList("kill", "-9", String.valueOf(targets.get(i))), null, null, 5000);
            }
        }
        return !isAlive(pid);
    }

    private static void collectDescendants(long pid, List<Long> out) {
        if (pid <= 0) return;
        java.io.File proc = new java.io.File("/proc");
        String[] names = proc.list();
        if (names == null) return;
        List<Long> direct = new ArrayList<Long>();
        for (String name : names) {
            if (name.isEmpty() || !Character.isDigit(name.charAt(0))) continue;
            long child;
            try { child = Long.parseLong(name); } catch (NumberFormatException ignored) { continue; }
            if (child == pid) continue;
            // 读取完整 stat 以取 ppid（rest[1] = field 4）
            java.io.BufferedReader r = null;
            try {
                r = new java.io.BufferedReader(new java.io.InputStreamReader(
                        new java.io.FileInputStream("/proc/" + child + "/stat"), "UTF-8"));
                String line = r.readLine();
                if (line == null) continue;
                int close = line.lastIndexOf(')');
                if (close < 0) continue;
                String[] rest = line.substring(close + 2).trim().split("\\s+");
                if (rest.length > 1 && Long.parseLong(rest[1]) == pid) direct.add(child);
            } catch (Throwable ignored) {
            } finally {
                if (r != null) try { r.close(); } catch (Throwable ignored) {}
            }
        }
        for (Long c : direct) {
            collectDescendants(c, out);
            out.add(c);
        }
    }

    public static boolean waitExit(long pid, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (!isAlive(pid)) return true;
            Util.sleep(150);
        }
        return !isAlive(pid);
    }

    public static boolean portOpen(String host, int port, int timeoutMs) {
        if (port <= 0) return false;
        String h = host == null || host.isEmpty() ? "127.0.0.1" : host;
        if (isLoopbackHost(h)) {
            // 部分 Linux/WSL 上 JVM 默认只绑定 IPv6 通配，单一 IPv4 探测会漏判。
            return tcpConnect("127.0.0.1", port, timeoutMs) || tcpConnect("::1", port, timeoutMs);
        }
        return tcpConnect(h, port, timeoutMs);
    }

    public static boolean tcpConnect(String host, int port, int timeoutMs) {
        if (port <= 0) return false;
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            try { s.close(); } catch (IOException ignored) {}
        }
    }

    private static boolean isLoopbackHost(String host) {
        return "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host)
                || "::1".equals(host) || "[::1]".equals(host);
    }

    public static boolean waitPortOpen(String host, int port, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (portOpen(host, port, 500)) return true;
            Util.sleep(150);
        }
        return portOpen(host, port, 500);
    }

    public static boolean waitPortClosed(String host, int port, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (!portOpen(host, port, 300)) return true;
            Util.sleep(150);
        }
        return !portOpen(host, port, 300);
    }

    /** Best-effort owner lookup for a listening TCP port. Returns null when unknown/unavailable. */
    public static Map<String, Object> portOwner(int port) {
        if (port <= 0) return null;
        try {
            Map<String, Object> owner = null;
            if (Util.WINDOWS) {
                Util.CommandResult r = Util.run(cmd("netstat", "-ano"), null, null, 8000);
                Matcher m = Pattern.compile("(?m)^\\s*TCP\\s+\\S+:(\\d+)\\s+\\S+\\s+LISTENING\\s+(\\d+)\\s*$").matcher(r.stdout);
                while (m.find()) {
                    if (Integer.parseInt(m.group(1)) == port) {
                        long pid = Long.parseLong(m.group(2));
                        owner = Json.map("pid", pid, "name", windowsProcessName(pid));
                        break;
                    }
                }
            } else {
                owner = posixPortOwner(port);
            }
            return owner;
        } catch (Exception e) {
            return null;
        }
    }

    private static String windowsProcessName(long pid) {
        try {
            Util.CommandResult r = Util.run(cmd("tasklist", "/FI", "PID eq " + pid, "/NH", "/FO", "CSV"), null, null, 5000);
            String line = r.stdout.trim();
            if (line.startsWith("\"")) {
                int end = line.indexOf('"', 1);
                if (end > 1) return line.substring(1, end);
            }
        } catch (Exception ignored) {}
        return "";
    }

    private static Map<String, Object> posixPortOwner(int port) {
        // ss is common on Linux CI; lsof covers macOS and minimal Linux installs.
        Util.CommandResult ss = Util.run(java.util.Arrays.asList("ss", "-ltnpH"), null, null, 5000);
        if (ss.exit == 0) {
            String name = "";
            long pid = -1;
            Matcher um = Pattern.compile("users:\\(\\(" + "\"([^\"]+)\",pid=(\\d+)" + "[^)]*\\)\\)").matcher(ss.stdout);
            for (String line : Util.splitLines(ss.stdout)) {
                if (!line.contains(":" + port + " ")) continue;
                Matcher lm = Pattern.compile(":(\\d+)\\s").matcher(line);
                boolean match = false;
                while (lm.find()) {
                    if (Integer.parseInt(lm.group(1)) == port) { match = true; break; }
                }
                if (!match) continue;
                Matcher um2 = Pattern.compile("\\(\\(\"([^\"]+)\",pid=(\\d+)").matcher(line);
                if (um2.find()) {
                    name = um2.group(1);
                    pid = Long.parseLong(um2.group(2));
                    break;
                }
            }
            if (pid > 0) return Json.map("pid", pid, "name", name);
        }
        Util.CommandResult lsof = Util.run(java.util.Arrays.asList("lsof", "-nP", "-iTCP:" + port, "-sTCP:LISTEN", "-Fpcn"), null, null, 5000);
        if (lsof.exit == 0 && !lsof.stdout.trim().isEmpty()) {
            long pid = -1;
            String name = "";
            for (String line : Util.splitLines(lsof.stdout)) {
                if (line.startsWith("p")) {
                    try { pid = Long.parseLong(line.substring(1).trim()); } catch (NumberFormatException ignored) {}
                } else if (line.startsWith("c")) {
                    name = line.substring(1).trim();
                }
                if (pid > 0 && !name.isEmpty()) break;
            }
            if (pid > 0) return Json.map("pid", pid, "name", name);
        }
        return null;
    }

    public static final class HttpResult {
        public final int code;
        public final String body;
        public final String error;

        HttpResult(int code, String body, String error) {
            this.code = code;
            this.body = body == null ? "" : body;
            this.error = error;
        }
    }

    public static HttpResult httpGet(String url, int timeoutMs) {
        HttpResult r = httpGetOnce(url, timeoutMs);
        if (r.code != -1) return r;
        for (String alt : alternateLoopbackUrls(url)) {
            HttpResult a = httpGetOnce(alt, timeoutMs);
            if (a.code != -1) return a;
        }
        return r;
    }

    private static HttpResult httpGetOnce(String url, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(false);
            int code = conn.getResponseCode();
            java.io.InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String body = in == null ? "" : new String(Util.toByteArray(in), java.nio.charset.StandardCharsets.UTF_8);
            return new HttpResult(code, Util.truncate(body, 4000), null);
        } catch (Exception e) {
            return new HttpResult(-1, "", e.toString());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 本机回环地址之间的备用 URL（IPv4 ↔ IPv6），用于 JVM 只监听单一协议族的场景。 */
    private static List<String> alternateLoopbackUrls(String url) {
        List<String> alts = new ArrayList<String>();
        try {
            URL u = new URL(url);
            String host = u.getHost();
            if (host == null) return alts;
            boolean v4 = "127.0.0.1".equals(host);
            boolean v6 = "::1".equals(host) || "[::1]".equals(host);
            boolean local = "localhost".equalsIgnoreCase(host);
            if (!v4 && !v6 && !local) return alts;
            String proto = u.getProtocol();
            int port = u.getPort();
            String file = u.getFile();
            if (local) {
                addAltUrl(alts, proto, "127.0.0.1", port, file);
                addAltUrl(alts, proto, "[::1]", port, file);
            } else if (v4) {
                addAltUrl(alts, proto, "[::1]", port, file);
            } else {
                addAltUrl(alts, proto, "127.0.0.1", port, file);
            }
        } catch (Exception ignored) {}
        return alts;
    }

    private static void addAltUrl(List<String> out, String proto, String host, int port, String file) {
        String s = proto + "://" + host + (port >= 0 ? ":" + port : "") + (file == null ? "" : file);
        if (!out.contains(s)) out.add(s);
    }

    private static List<String> cmd(String... parts) {
        List<String> l = new ArrayList<String>();
        for (String p : parts) l.add(p);
        if (Util.WINDOWS && !l.isEmpty()) {
            String exe = l.get(0).toLowerCase();
            if (!exe.endsWith(".exe") && !exe.endsWith(".cmd") && !exe.endsWith(".bat")) {
                List<String> out = new ArrayList<String>();
                out.add("cmd.exe");
                out.add("/c");
                out.add(l.get(0));
                out.addAll(l.subList(1, l.size()));
                return out;
            }
        }
        return l;
    }
}
