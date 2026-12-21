package com.example.hotdev.agent;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Phase 0 prototype for the java-hot-dev L2 agent.
 * Public java.lang.instrument API only; Java 8 compatible; fail-open on startup errors.
 */
public class HotdevAgent {

    private static Instrumentation inst;
    private static final List<File> roots = new ArrayList<File>();
    private static boolean structuralReject = true;
    private static String token = "";
    private static ServerSocket server;
    private static final AtomicBoolean running = new AtomicBoolean(false);

    public static void premain(String agentArgs, Instrumentation instrumentation) {
        inst = instrumentation;
        try {
            Properties args = parseArgs(agentArgs);
            String configPath = args.getProperty("config");
            if (configPath == null) {
                log("no config=<path> agent arg; L2 disabled");
                return;
            }
            Properties config = loadProperties(new File(configPath));
            token = config.getProperty("token", "");
            structuralReject = !"attempt".equalsIgnoreCase(config.getProperty("structural", "reject"));
            for (String key : config.stringPropertyNames()) {
                if (key.startsWith("root.")) {
                    roots.add(new File(config.getProperty(key)).getCanonicalFile());
                }
            }
            if (roots.isEmpty()) {
                roots.add(new File(config.getProperty("root", ".")).getCanonicalFile());
            }
            String handshake = config.getProperty("handshake");
            if (handshake == null) {
                log("no handshake=<path> in config; L2 disabled");
                return;
            }
            server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            int port = server.getLocalPort();
            Properties hs = new Properties();
            hs.setProperty("port", String.valueOf(port));
            hs.setProperty("token", token);
            File hf = new File(handshake);
            File parent = hf.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            OutputStream os = new FileOutputStream(hf);
            try {
                hs.store(os, "hotdev agent handshake");
            } finally {
                os.close();
            }
            running.set(true);
            Thread t = new Thread(new Runnable() {
                public void run() {
                    serve();
                }
            }, "hotdev-agent");
            t.setDaemon(true);
            t.start();
            log("listening on 127.0.0.1:" + port + " roots=" + roots.size()
                    + " structuralReject=" + structuralReject);
        } catch (Throwable e) {
            log("init failed (fail-open): " + e);
        }
    }

    private static void serve() {
        while (running.get()) {
            Socket s = null;
            try {
                s = server.accept();
                handle(s);
            } catch (Throwable e) {
                if (running.get()) {
                    log("connection error: " + e);
                }
            } finally {
                if (s != null) {
                    try {
                        s.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }

    private static void handle(Socket s) throws IOException {
        s.setSoTimeout(15000);
        BufferedReader in = new BufferedReader(
                new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
        PrintWriter out = new PrintWriter(
                new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8), true);
        String auth = in.readLine();
        if (auth == null || !auth.equals("TOKEN " + token)) {
            out.println("ERR auth");
            return;
        }
        String line;
        while ((line = in.readLine()) != null) {
            if (line.equals("STATUS")) {
                out.println("OK roots=" + roots.size());
            } else if (line.startsWith("APPLY ")) {
                out.println(apply(line.substring(6).trim()));
            } else if (line.equals("QUIT")) {
                out.println("BYE");
                break;
            } else {
                out.println("ERR unknown command");
            }
        }
    }

    private static String apply(String spec) {
        try {
            int sp = spec.indexOf(' ');
            if (sp <= 0) {
                return "ERR bad apply spec";
            }
            int rootIdx = Integer.parseInt(spec.substring(0, sp));
            if (rootIdx < 0 || rootIdx >= roots.size()) {
                return "ERR bad root index";
            }
            String cls = spec.substring(sp + 1).trim();
            File root = roots.get(rootIdx);
            File f = new File(root, cls.replace('.', File.separatorChar) + ".class").getCanonicalFile();
            String rootPrefix = root.getPath().endsWith(File.separator) ? root.getPath() : root.getPath() + File.separator;
            if (!f.getPath().startsWith(rootPrefix)) {
                return "ERR path outside root";
            }
            Class<?> c;
            try {
                c = Class.forName(cls, false, ClassLoader.getSystemClassLoader());
            } catch (Throwable e) {
                return "NOT_LOADED " + cls;
            }
            if (c.getClassLoader() == null) {
                return "ERR bootstrap class not modifiable";
            }
            if (!f.isFile()) {
                return "ERR class file missing " + f;
            }
            byte[] bytes = Files.readAllBytes(f.toPath());
            ClassMeta meta = ClassMeta.parse(bytes);
            if (!meta.name.equals(cls.replace('.', '/'))) {
                return "ERR class name mismatch " + meta.name;
            }
            String diff = diff(c, meta);
            if (diff != null && structuralReject) {
                return "RESTART_REQUIRED " + cls + " " + diff;
            }
            try {
                inst.redefineClasses(new ClassDefinition[] { new ClassDefinition(c, bytes) });
                return "OK " + cls + (diff == null ? "" : " (structural attempted: " + diff + ")");
            } catch (Throwable e) {
                Throwable cause = e;
                while (cause.getCause() != null && cause.getCause() != cause) {
                    cause = cause.getCause();
                }
                return "REJECTED " + cls + " " + cause.getClass().getName() + ": " + cause.getMessage();
            }
        } catch (Throwable e) {
            return "ERR " + e.getClass().getName() + ": " + e.getMessage();
        }
    }

    private static String diff(Class<?> c, ClassMeta meta) {
        String oldSuper = c.getSuperclass() == null ? null : internalName(c.getSuperclass());
        if (!eq(oldSuper, meta.superName)) {
            return "superclass " + oldSuper + " -> " + meta.superName;
        }
        Set<String> oldIfaces = new TreeSet<String>();
        for (Class<?> i : c.getInterfaces()) {
            oldIfaces.add(internalName(i));
        }
        Set<String> newIfaces = new TreeSet<String>(meta.interfaces);
        if (!oldIfaces.equals(newIfaces)) {
            return "interfaces " + oldIfaces + " -> " + newIfaces;
        }
        Set<String> oldFields = new TreeSet<String>();
        for (java.lang.reflect.Field f : c.getDeclaredFields()) {
            if (f.isSynthetic()) {
                continue;
            }
            oldFields.add(f.getName() + ":" + descriptor(f.getType()));
        }
        if (!oldFields.equals(meta.fields)) {
            return "fields " + oldFields + " -> " + meta.fields;
        }
        Set<String> oldMethods = new TreeSet<String>();
        for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
            if (m.isSynthetic()) {
                continue;
            }
            StringBuilder sb = new StringBuilder("(");
            for (Class<?> p : m.getParameterTypes()) {
                sb.append(descriptor(p));
            }
            sb.append(')').append(descriptor(m.getReturnType()));
            oldMethods.add(m.getName() + ":" + sb.toString());
        }
        Set<String> newMethods = new TreeSet<String>();
        for (String m : meta.methods) {
            newMethods.add(m);
        }
        if (!oldMethods.equals(newMethods)) {
            return "methods " + oldMethods + " -> " + newMethods;
        }
        return null;
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private static String internalName(Class<?> c) {
        return c.getName().replace('.', '/');
    }

    private static String descriptor(Class<?> t) {
        if (t.isPrimitive()) {
            if (t == int.class) return "I";
            if (t == long.class) return "J";
            if (t == boolean.class) return "Z";
            if (t == byte.class) return "B";
            if (t == char.class) return "C";
            if (t == short.class) return "S";
            if (t == float.class) return "F";
            if (t == double.class) return "D";
            if (t == void.class) return "V";
        }
        if (t.isArray()) {
            return t.getName().replace('.', '/');
        }
        return "L" + t.getName().replace('.', '/') + ";";
    }

    private static Properties parseArgs(String agentArgs) {
        Properties p = new Properties();
        if (agentArgs == null) {
            return p;
        }
        for (String part : agentArgs.split(",")) {
            int i = part.indexOf('=');
            if (i > 0) {
                p.setProperty(part.substring(0, i).trim(), part.substring(i + 1).trim());
            }
        }
        return p;
    }

    private static Properties loadProperties(File f) throws IOException {
        Properties p = new Properties();
        InputStream in = new FileInputStream(f);
        try {
            p.load(in);
        } finally {
            in.close();
        }
        return p;
    }

    private static void log(String msg) {
        System.out.println("[hotdev-agent] " + msg);
    }

    static final class ClassMeta {
        String name;
        String superName;
        List<String> interfaces = new ArrayList<String>();
        Set<String> fields = new TreeSet<String>();
        Set<String> methods = new TreeSet<String>();

        static ClassMeta parse(byte[] bytes) throws IOException {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
            int magic = in.readInt();
            if (magic != 0xCAFEBABE) {
                throw new IOException("bad class magic");
            }
            in.readUnsignedShort();
            in.readUnsignedShort();
            int cpCount = in.readUnsignedShort();
            String[] utf8 = new String[cpCount];
            int[] classNameIdx = new int[cpCount];
            for (int i = 1; i < cpCount; i++) {
                int tag = in.readUnsignedByte();
                switch (tag) {
                    case 1:
                        utf8[i] = in.readUTF();
                        break;
                    case 3:
                    case 4:
                        in.skipBytes(4);
                        break;
                    case 5:
                    case 6:
                        in.skipBytes(8);
                        i++;
                        break;
                    case 7:
                        classNameIdx[i] = in.readUnsignedShort();
                        break;
                    case 8:
                    case 16:
                    case 19:
                    case 20:
                        in.skipBytes(2);
                        break;
                    case 9:
                    case 10:
                    case 11:
                    case 12:
                    case 17:
                    case 18:
                        in.skipBytes(4);
                        break;
                    case 15:
                        in.skipBytes(3);
                        break;
                    default:
                        throw new IOException("unknown constant pool tag " + tag);
                }
            }
            in.readUnsignedShort();
            int thisIdx = in.readUnsignedShort();
            int superIdx = in.readUnsignedShort();
            ClassMeta m = new ClassMeta();
            m.name = utf8[classNameIdx[thisIdx]];
            m.superName = superIdx == 0 ? null : utf8[classNameIdx[superIdx]];
            int ic = in.readUnsignedShort();
            for (int i = 0; i < ic; i++) {
                int idx = in.readUnsignedShort();
                m.interfaces.add(utf8[classNameIdx[idx]]);
            }
            int fc = in.readUnsignedShort();
            for (int i = 0; i < fc; i++) {
                int access = in.readUnsignedShort();
                int ni = in.readUnsignedShort();
                int di = in.readUnsignedShort();
                skipAttributes(in);
                if ((access & 0x1000) == 0) {
                    m.fields.add(utf8[ni] + ":" + utf8[di]);
                }
            }
            int mc = in.readUnsignedShort();
            for (int i = 0; i < mc; i++) {
                int access = in.readUnsignedShort();
                int ni = in.readUnsignedShort();
                int di = in.readUnsignedShort();
                skipAttributes(in);
                String methodName = utf8[ni];
                if ((access & 0x1000) == 0 && !methodName.startsWith("<")) {
                    m.methods.add(methodName + ":" + utf8[di]);
                }
            }
            return m;
        }

        private static void skipAttributes(DataInputStream in) throws IOException {
            int count = in.readUnsignedShort();
            for (int i = 0; i < count; i++) {
                in.readUnsignedShort();
                long len = in.readInt() & 0xFFFFFFFFL;
                skipFully(in, len);
            }
        }

        private static void skipFully(DataInputStream in, long n) throws IOException {
            while (n > 0) {
                long skipped = in.skip(n);
                if (skipped <= 0) {
                    if (in.read() < 0) {
                        throw new EOFException();
                    }
                    skipped = 1;
                }
                n -= skipped;
            }
        }
    }
}
