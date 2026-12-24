package com.liven.agent;

import com.liven.ClassFile;
import com.liven.Util;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

/** Java agent entry for L2 hot reload. Runs a tiny loopback control server. */
public final class LivenAgent {
    private static final int MAX_LINE = 8192;
    private static Instrumentation instrumentation;

    private LivenAgent() {}

    public static void premain(String agentArgs, Instrumentation inst) {
        try {
            run(agentArgs, inst);
        } catch (Throwable t) {
            // Fail-open: never prevent the application from starting.
            System.out.println("[liven-agent] init failed (fail-open): " + t);
            t.printStackTrace(System.out);
        }
    }

    public static void agentmain(String agentArgs, Instrumentation inst) {
        premain(agentArgs, inst);
    }

    private static void run(String agentArgs, Instrumentation inst) throws Exception {
        instrumentation = inst;
        if (agentArgs == null) agentArgs = "";
        String configPath = null;
        for (String part : agentArgs.split(",")) {
            String p = part.trim();
            if (p.startsWith("config=")) configPath = p.substring("config=".length()).trim();
        }
        if (configPath == null || configPath.isEmpty()) throw new IllegalArgumentException("missing config=<path> agent arg");
        Properties cfg = new Properties();
        FileInputStream in = new FileInputStream(configPath);
        try { cfg.load(in); } finally { in.close(); }

        String token = cfg.getProperty("token", "");
        if (token.isEmpty()) throw new IllegalArgumentException("empty token in agent config");
        String handshake = cfg.getProperty("handshake", "");
        if (handshake.isEmpty()) throw new IllegalArgumentException("missing handshake path in agent config");
        boolean structuralReject = !"attempt".equalsIgnoreCase(cfg.getProperty("structural", "reject"));
        List<File> roots = new ArrayList<File>();
        for (int i = 0; i < 16; i++) {
            String r = cfg.getProperty("root." + i);
            if (r == null || r.trim().isEmpty()) continue;
            File rf = new File(r.trim());
            if (!rf.isDirectory()) throw new IllegalArgumentException("root." + i + " is not a directory: " + r);
            roots.add(new File(rf.getCanonicalPath()));
        }
        if (roots.isEmpty()) throw new IllegalArgumentException("no root.N configured");

        // 绑定通配地址以兼容只启用 IPv6 双栈的系统（如部分 WSL/Linux 环境）；accept 后只接受回环对端。
        ServerSocket server = new ServerSocket(0, 16);
        server.setReuseAddress(true);
        int port = server.getLocalPort();
        String hs = "#liven agent handshake\nport=" + port + "\ntoken=" + token + "\npid=" + currentPid() + "\n";
        Util.writeTextAtomic(new File(handshake), hs);
        System.out.println("[liven-agent] listening on loopback port=" + port + " roots=" + roots.size()
                + " structuralReject=" + structuralReject);

        final ServerSocket srv = server;
        final List<File> fRoots = roots;
        final String fToken = token;
        final boolean fReject = structuralReject;
        Thread t = new Thread(new Runnable() {
            public void run() {
                while (!srv.isClosed()) {
                    try {
                        final Socket client = srv.accept();
                        if (!isLoopbackPeer(client.getInetAddress())) {
                            try { client.close(); } catch (Throwable ignored) {}
                            continue;
                        }
                        Thread handler = new Thread(new Runnable() {
                            public void run() { handleClient(client, fRoots, fToken, fReject); }
                        }, "liven-agent-conn");
                        handler.setDaemon(true);
                        handler.start();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }, "liven-agent-accept");
        t.setDaemon(true);
        t.start();
    }

    private static boolean isLoopbackPeer(InetAddress a) {
        if (a == null) return false;
        if (a.isLoopbackAddress()) return true;
        String h = a.getHostAddress();
        // 双栈 JVM 的 IPv4 回环可能以 IPv4-mapped IPv6 形式出现。
        return h != null && (h.startsWith("::ffff:127.") || h.startsWith("::ffff:7f"));
    }

    private static long currentPid() {
        try {
            String n = java.lang.management.ManagementFactory.getRuntimeMXBean().getName();
            int at = n.indexOf('@');
            return Long.parseLong(at > 0 ? n.substring(0, at) : n);
        } catch (Throwable e) {
            return -1;
        }
    }

    private static void handleClient(Socket socket, List<File> roots, String token, boolean structuralReject) {
        try {
            socket.setSoTimeout(30000);
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            BufferedWriter out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
            String auth = in.readLine();
            if (auth == null || !auth.equals("TOKEN " + token)) {
                writeLine(out, "ERR auth");
                return;
            }
            writeLine(out, "OK");
            String line;
            while ((line = in.readLine()) != null) {
                if (line.length() > MAX_LINE) line = line.substring(0, MAX_LINE);
                String cmd = line.trim();
                if (cmd.isEmpty()) continue;
                if (cmd.equals("QUIT")) {
                    writeLine(out, "BYE");
                    break;
                }
                if (cmd.equals("PING")) {
                    writeLine(out, "PONG");
                } else if (cmd.equals("STATUS")) {
                    writeLine(out, "OK roots=" + roots.size() + " structuralReject=" + structuralReject);
                } else if (cmd.startsWith("APPLY ")) {
                    String resp;
                    try {
                        resp = apply(cmd, roots, structuralReject);
                    } catch (Throwable e) {
                        resp = "ERR " + e.getClass().getName() + ": " + oneLine(String.valueOf(e.getMessage()));
                    }
                    writeLine(out, resp);
                } else {
                    writeLine(out, "ERR unknown_command");
                }
            }
        } catch (SocketTimeoutException ignored) {
        } catch (Throwable ignored) {
        } finally {
            try { socket.close(); } catch (Throwable ignored) {}
        }
    }

    private static void writeLine(BufferedWriter out, String s) {
        try {
            out.write(s);
            out.write('\n');
            out.flush();
        } catch (Throwable ignored) {}
    }

    private static String apply(String cmd, List<File> roots, boolean structuralReject) throws Exception {
        // APPLY <rootIndex> <binaryClassName>
        String[] parts = cmd.split("\\s+");
        if (parts.length < 3) return "ERR bad_apply";
        int idx;
        try { idx = Integer.parseInt(parts[1]); } catch (NumberFormatException e) { return "ERR bad_root_index"; }
        if (idx < 0 || idx >= roots.size()) return "ERR bad_root_index";
        String fqcn = parts[2];
        if (!fqcn.matches("[A-Za-z_$][\\w$]*(\\.[A-Za-z_$][\\w$]*)*")) return "ERR bad_class_name";
        File root = roots.get(idx);
        File classFile = new File(root, fqcn.replace('.', '/') + ".class");
        String rootCanon = root.getCanonicalPath();
        String fileCanon = classFile.getCanonicalPath();
        if (!isInside(rootCanon, fileCanon)) return "ERR path_escape " + fqcn;
        if (!classFile.isFile()) return "NOT_LOADED " + fqcn + " (class file missing)";
        byte[] bytes = Util.readBytes(classFile);
        ClassFile cf;
        try {
            cf = ClassFile.parse(bytes);
        } catch (Throwable e) {
            return "ERR parse_error " + fqcn + ": " + oneLine(e.toString());
        }
        Class<?> clazz;
        try {
            clazz = Class.forName(fqcn, false, ClassLoader.getSystemClassLoader());
        } catch (ClassNotFoundException e) {
            return "NOT_LOADED " + fqcn;
        } catch (LinkageError e) {
            return "ERR linkage " + fqcn + ": " + oneLine(e.toString());
        }
        if (clazz.getClassLoader() == null) return "ERR bootstrap_class " + fqcn;
        try {
            ProtectionDomain pd = clazz.getProtectionDomain();
            CodeSource cs = pd == null ? null : pd.getCodeSource();
            if (cs != null && cs.getLocation() != null) {
                File loc = new File(cs.getLocation().toURI());
                String locCanon = loc.getCanonicalPath();
                if (!isInside(rootCanon, locCanon) && !locCanon.equals(rootCanon)) {
                    return "LOADER_MISMATCH " + fqcn + " loadedFrom=" + locCanon;
                }
            }
        } catch (Throwable ignored) {
        }

        List<String> diffs = structuralDiff(clazz, cf);
        if (!diffs.isEmpty() && structuralReject) {
            return "RESTART_REQUIRED " + fqcn + " " + join(diffs, ", ");
        }
        try {
            if (instrumentation == null) return "ERR no_instrumentation";
            instrumentation.redefineClasses(new ClassDefinition[]{new ClassDefinition(clazz, bytes)});
            if (!diffs.isEmpty()) return "OK " + fqcn + " (structural attempted: " + join(diffs, ", ") + ")";
            return "OK " + fqcn;
        } catch (UnsupportedOperationException e) {
            return "REJECTED " + fqcn + " " + e.getClass().getName() + ": " + oneLine(e.getMessage());
        } catch (Throwable e) {
            Throwable cause = e;
            while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
            return "REJECTED " + fqcn + " " + cause.getClass().getName() + ": " + oneLine(cause.getMessage());
        }
    }

    private static boolean isInside(String root, String child) {
        if (Util.WINDOWS) {
            return child.toLowerCase().startsWith(root.toLowerCase());
        }
        return child.startsWith(root);
    }

    private static List<String> structuralDiff(Class<?> clazz, ClassFile cf) {
        List<String> diffs = new ArrayList<String>();
        String oldSuper = clazz.getSuperclass() == null ? null : clazz.getSuperclass().getName().replace('.', '/');
        if (!eq(oldSuper, cf.superName)) diffs.add("super [" + oldSuper + "] -> [" + cf.superName + "]");
        Set<String> oldIfs = new TreeSet<String>();
        for (Class<?> i : clazz.getInterfaces()) oldIfs.add(i.getName().replace('.', '/'));
        Set<String> newIfs = new TreeSet<String>(cf.interfaces);
        if (!oldIfs.equals(newIfs)) diffs.add("interfaces " + oldIfs + " -> " + newIfs);

        Set<String> oldFields = new TreeSet<String>();
        for (Field f : clazz.getDeclaredFields()) {
            if (f.isSynthetic()) continue;
            oldFields.add(f.getName() + ":" + descriptor(f.getType()));
        }
        Set<String> newFields = new TreeSet<String>();
        for (ClassFile.Member f : cf.fields) {
            if (f.isSynthetic()) continue;
            newFields.add(f.name + ":" + f.descriptor);
        }
        if (!oldFields.equals(newFields)) diffs.add("fields " + oldFields + " -> " + newFields);

        Set<String> oldMethods = new TreeSet<String>();
        for (Method m : clazz.getDeclaredMethods()) {
            if (m.isSynthetic()) continue;
            oldMethods.add(m.getName() + ":" + methodDescriptor(m));
        }
        Set<String> newMethods = new TreeSet<String>();
        for (ClassFile.Member m : cf.methods) {
            if (m.isSynthetic() || m.name.startsWith("<")) continue;
            newMethods.add(m.name + ":" + m.descriptor);
        }
        if (!oldMethods.equals(newMethods)) diffs.add("methods " + oldMethods + " -> " + newMethods);
        return diffs;
    }

    private static String methodDescriptor(Method m) {
        StringBuilder sb = new StringBuilder("(");
        for (Class<?> p : m.getParameterTypes()) sb.append(descriptor(p));
        sb.append(')').append(descriptor(m.getReturnType()));
        return sb.toString();
    }

    private static String descriptor(Class<?> c) {
        if (c == void.class) return "V";
        if (c == boolean.class) return "Z";
        if (c == byte.class) return "B";
        if (c == char.class) return "C";
        if (c == short.class) return "S";
        if (c == int.class) return "I";
        if (c == long.class) return "J";
        if (c == float.class) return "F";
        if (c == double.class) return "D";
        if (c.isArray()) return "[" + descriptor(c.getComponentType());
        return "L" + c.getName().replace('.', '/') + ";";
    }

    private static boolean eq(Object a, Object b) {
        return a == null ? b == null : a.equals(b);
    }

    private static String join(List<String> l, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < l.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(l.get(i));
        }
        return sb.toString();
    }

    private static String oneLine(String s) {
        if (s == null) return "";
        return s.replace('\n', ' ').replace('\r', ' ');
    }
}
