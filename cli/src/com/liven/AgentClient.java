package com.liven;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/** Client for the L2 agent control socket. */
public final class AgentClient {
    private AgentClient() {}

    public static final class ApplyOutcome {
        public final String className;
        public final String raw;
        public final String kind; // ok | not_loaded | restart_required | rejected | error
        public final String detail;

        ApplyOutcome(String className, String raw) {
            this.className = className;
            this.raw = raw == null ? "" : raw;
            String r = this.raw.trim();
            if (r.startsWith("OK")) {
                this.kind = "ok";
                this.detail = r.length() > 2 ? r.substring(2).trim() : "";
            } else if (r.startsWith("NOT_LOADED")) {
                this.kind = "not_loaded";
                this.detail = r.substring("NOT_LOADED".length()).trim();
            } else if (r.startsWith("RESTART_REQUIRED")) {
                this.kind = "restart_required";
                this.detail = r.substring("RESTART_REQUIRED".length()).trim();
            } else if (r.startsWith("REJECTED")) {
                this.kind = "rejected";
                this.detail = r.substring("REJECTED".length()).trim();
            } else {
                this.kind = "error";
                this.detail = r;
            }
        }
    }

    private static Socket connect(int port) throws Exception {
        Exception last = null;
        String[] hosts = {"127.0.0.1", "::1"};
        for (String host : hosts) {
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(host, port), 3000);
                return s;
            } catch (Exception e) {
                last = e;
                try { s.close(); } catch (Exception ignored) {}
            }
        }
        if (last != null) throw last;
        throw new java.io.IOException("cannot connect to agent on loopback port " + port);
    }

    private static Properties readHandshake(File f) {
        if (f == null || !f.isFile()) throw new LivenException(5, "Agent handshake not found: " + f);
        try {
            Properties p = new Properties();
            FileInputStream in = new FileInputStream(f);
            try { p.load(in); } finally { in.close(); }
            return p;
        } catch (Exception e) {
            throw new LivenException(5, "Cannot read agent handshake " + f + ": " + e.getMessage());
        }
    }

    public static String status(File handshakeFile) {
        Properties p = readHandshake(handshakeFile);
        String port = p.getProperty("port");
        String token = p.getProperty("token");
        if (port == null || token == null) throw new LivenException(5, "Invalid agent handshake file: " + handshakeFile);
        Socket s = null;
        try {
            s = connect(Integer.parseInt(port));
            s.setSoTimeout(5000);
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            BufferedWriter out = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));
            send(out, "TOKEN " + token);
            String auth = in.readLine();
            if (auth == null || !auth.startsWith("OK")) throw new LivenException(5, "Agent auth failed: " + auth);
            send(out, "STATUS");
            String resp = in.readLine();
            send(out, "QUIT");
            return resp == null ? "" : resp.trim();
        } catch (LivenException e) {
            throw e;
        } catch (Exception e) {
            throw new LivenException(5, "Agent unreachable: " + e.toString());
        } finally {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    public static List<ApplyOutcome> apply(File handshakeFile, int rootIndex, List<String> classNames) {
        Properties p = readHandshake(handshakeFile);
        String port = p.getProperty("port");
        String token = p.getProperty("token");
        if (port == null || token == null) throw new LivenException(5, "Invalid agent handshake file: " + handshakeFile);
        List<ApplyOutcome> outList = new ArrayList<ApplyOutcome>();
        Socket s = null;
        try {
            s = connect(Integer.parseInt(port));
            s.setSoTimeout(30000);
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            BufferedWriter out = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));
            send(out, "TOKEN " + token);
            String auth = in.readLine();
            if (auth == null || !auth.startsWith("OK")) throw new LivenException(5, "Agent auth failed: " + auth);
            for (String cn : classNames) {
                send(out, "APPLY " + rootIndex + " " + cn);
                String resp = in.readLine();
                outList.add(new ApplyOutcome(cn, resp));
            }
            try {
                send(out, "QUIT");
                in.readLine();
            } catch (Exception ignored) {}
        } catch (LivenException e) {
            throw e;
        } catch (Exception e) {
            throw new LivenException(5, "Agent apply failed: " + e.toString());
        } finally {
            try { s.close(); } catch (Exception ignored) {}
        }
        return outList;
    }

    private static void send(BufferedWriter out, String line) throws Exception {
        out.write(line);
        out.write('\n');
        out.flush();
    }

    public static Map<String, Object> outcomeMap(ApplyOutcome o) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("class", o.className);
        m.put("result", o.kind);
        m.put("detail", o.detail);
        return m;
    }
}
