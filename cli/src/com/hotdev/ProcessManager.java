package com.hotdev;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

public final class ProcessManager {
    private ProcessManager() {}

    public static boolean isAlive(long pid) {
        if (pid <= 0) return false;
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
        List<String> args = new ArrayList<String>();
        args.add("kill");
        args.add(force ? "-9" : "-TERM");
        args.add(String.valueOf(pid));
        Util.run(args, null, null, 5000);
        if (!force) {
            for (int i = 0; i < 20; i++) {
                if (!isAlive(pid)) return true;
                Util.sleep(100);
            }
            Util.run(java.util.Arrays.asList("kill", "-9", String.valueOf(pid)), null, null, 5000);
        }
        return !isAlive(pid);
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
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host == null ? "127.0.0.1" : host, port), timeoutMs);
            return true;
        } catch (IOException e) {
            return false;
        } finally {
            try { s.close(); } catch (IOException ignored) {}
        }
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
            return new HttpResult(code, Util.truncate(body, 500), null);
        } catch (Exception e) {
            return new HttpResult(-1, "", e.toString());
        } finally {
            if (conn != null) conn.disconnect();
        }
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
