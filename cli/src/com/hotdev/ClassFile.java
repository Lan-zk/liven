package com.hotdev;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Semantic class file reader for hot-reload prechecks (no external deps). */
public final class ClassFile {
    public int minor;
    public int major;
    public int access;
    public String name;          // internal name: com/example/Foo
    public String superName;     // internal name or null
    public List<String> interfaces = new ArrayList<String>();
    public List<Member> fields = new ArrayList<Member>();
    public List<Member> methods = new ArrayList<Member>();
    public String annotations = ""; // normalized runtime annotations
    public boolean hasMainMethod;
    public boolean hasSpringBootApplication;

    public String binaryName() {
        return name == null ? null : name.replace('/', '.');
    }

    public static final class Member {
        public String name;
        public String descriptor;
        public int access;
        public String constantValue;
        public String annotations = "";
        public String codeSha; // null when no Code attribute
        public boolean hasCode;

        public String key() {
            return name + descriptor;
        }

        public boolean isSynthetic() {
            return (access & 0x1000) != 0;
        }

        public boolean isStatic() {
            return (access & 0x0008) != 0;
        }

        public boolean isPublic() {
            return (access & 0x0001) != 0;
        }
    }

    public static ClassFile parse(byte[] bytes) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        int magic = in.readInt();
        if (magic != 0xCAFEBABE) throw new IOException("Not a class file (bad magic)");
        ClassFile cf = new ClassFile();
        cf.minor = in.readUnsignedShort();
        cf.major = in.readUnsignedShort();
        Cp cp = Cp.read(in);
        cf.access = in.readUnsignedShort();
        int thisIdx = in.readUnsignedShort();
        cf.name = cp.className(thisIdx);
        int superIdx = in.readUnsignedShort();
        cf.superName = superIdx == 0 ? null : cp.className(superIdx);
        int ic = in.readUnsignedShort();
        for (int i = 0; i < ic; i++) cf.interfaces.add(cp.className(in.readUnsignedShort()));

        int fc = in.readUnsignedShort();
        for (int i = 0; i < fc; i++) cf.fields.add(readMember(in, cp, true));
        int mc = in.readUnsignedShort();
        for (int i = 0; i < mc; i++) cf.methods.add(readMember(in, cp, false));
        cf.annotations = readAttributes(in, cp, cf, null);

        for (Member m : cf.methods) {
            if ("main".equals(m.name) && "([Ljava/lang/String;)V".equals(m.descriptor)
                    && m.isPublic() && m.isStatic()) {
                cf.hasMainMethod = true;
            }
        }
        cf.hasSpringBootApplication = cf.annotations.contains("Lorg/springframework/boot/autoconfigure/SpringBootApplication;")
                || cf.annotations.contains("Lorg/springframework/boot/SpringBootConfiguration;");
        return cf;
    }

    private static Member readMember(DataInputStream in, Cp cp, boolean field) throws IOException {
        Member m = new Member();
        m.access = in.readUnsignedShort();
        m.name = cp.utf8(in.readUnsignedShort());
        m.descriptor = cp.utf8(in.readUnsignedShort());
        int ac = in.readUnsignedShort();
        for (int i = 0; i < ac; i++) {
            String attrName = cp.utf8(in.readUnsignedShort());
            int len = in.readInt();
            byte[] data = new byte[len];
            in.readFully(data);
            if ("Code".equals(attrName)) {
                m.hasCode = true;
                m.codeSha = Util.sha256Hex(data);
            } else if ("ConstantValue".equals(attrName)) {
                if (len >= 2) {
                    int idx = ((data[0] & 0xff) << 8) | (data[1] & 0xff);
                    m.constantValue = cp.constValue(idx);
                }
            } else if (isAnnotationAttr(attrName)) {
                String a = parseAnnotationAttribute(attrName, data, cp);
                if (a.length() > 0) m.annotations = m.annotations.length() == 0 ? a : m.annotations + ";" + a;
            }
        }
        return m;
    }

    private static String readAttributes(DataInputStream in, Cp cp, ClassFile cf, Member owner) throws IOException {
        int ac = in.readUnsignedShort();
        StringBuilder anns = new StringBuilder();
        for (int i = 0; i < ac; i++) {
            String attrName = cp.utf8(in.readUnsignedShort());
            int len = in.readInt();
            byte[] data = new byte[len];
            in.readFully(data);
            if (isAnnotationAttr(attrName)) {
                String a = parseAnnotationAttribute(attrName, data, cp);
                if (a.length() > 0) {
                    if (anns.length() > 0) anns.append(';');
                    anns.append(a);
                }
            }
        }
        return anns.toString();
    }

    private static boolean isAnnotationAttr(String n) {
        return "RuntimeVisibleAnnotations".equals(n)
                || "RuntimeInvisibleAnnotations".equals(n)
                || "RuntimeVisibleParameterAnnotations".equals(n)
                || "RuntimeInvisibleParameterAnnotations".equals(n)
                || "AnnotationDefault".equals(n);
    }

    private static String parseAnnotationAttribute(String attrName, byte[] data, Cp cp) throws IOException {
        SmallIn in = new SmallIn(data);
        if ("AnnotationDefault".equals(attrName)) {
            return "default=" + readElementValue(in, cp);
        }
        if ("RuntimeVisibleParameterAnnotations".equals(attrName) || "RuntimeInvisibleParameterAnnotations".equals(attrName)) {
            int params = in.u1();
            StringBuilder sb = new StringBuilder("params[");
            for (int p = 0; p < params; p++) {
                if (p > 0) sb.append(',');
                int n = in.u2();
                sb.append(readAnnotations(in, cp, n));
            }
            sb.append(']');
            return sb.toString();
        }
        int n = in.u2();
        return readAnnotations(in, cp, n);
    }

    private static String readAnnotations(SmallIn in, Cp cp, int n) throws IOException {
        List<String> list = new ArrayList<String>();
        for (int i = 0; i < n; i++) list.add(readAnnotation(in, cp));
        Collections.sort(list);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(list.get(i));
        }
        return "{" + sb + "}";
    }

    private static String readAnnotation(SmallIn in, Cp cp) throws IOException {
        String type = cp.utf8(in.u2());
        int pairs = in.u2();
        Map<String, String> vals = new TreeMap<String, String>();
        for (int i = 0; i < pairs; i++) {
            String key = cp.utf8(in.u2());
            vals.put(key, readElementValue(in, cp));
        }
        StringBuilder sb = new StringBuilder();
        sb.append('@').append(type);
        if (!vals.isEmpty()) {
            sb.append('(');
            boolean first = true;
            for (Map.Entry<String, String> e : vals.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append(e.getKey()).append('=').append(e.getValue());
            }
            sb.append(')');
        }
        return sb.toString();
    }

    private static String readElementValue(SmallIn in, Cp cp) throws IOException {
        int tag = in.u1();
        switch (tag) {
            case 'B': case 'C': case 'D': case 'F': case 'I': case 'J': case 'S': case 'Z':
                return ((char) tag) + ":" + cp.constValue(in.u2());
            case 's':
                return "s:" + cp.utf8(in.u2());
            case 'e': {
                String type = cp.utf8(in.u2());
                String name = cp.utf8(in.u2());
                return "e:" + type + "." + name;
            }
            case 'c':
                return "c:" + cp.utf8(in.u2());
            case '@':
                return readAnnotation(in, cp);
            case '[': {
                int n = in.u2();
                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < n; i++) {
                    if (i > 0) sb.append(',');
                    sb.append(readElementValue(in, cp));
                }
                return sb.append(']').toString();
            }
            default:
                throw new IOException("Bad annotation element tag " + tag);
        }
    }

    /** Constant pool with just enough decoding for annotations and names. */
    static final class Cp {
        private int[] tags;
        private String[] utf8;
        private int[] classNameIdx;
        private int[] stringIdx;
        private String[] constValues;
        private byte[] rawKind; // for int/float/long/double
        private long[] rawBits;
        private int[] refA;
        private int[] refB;

        static Cp read(DataInputStream in) throws IOException {
            Cp cp = new Cp();
            int count = in.readUnsignedShort();
            cp.tags = new int[count];
            cp.utf8 = new String[count];
            cp.classNameIdx = new int[count];
            cp.stringIdx = new int[count];
            cp.constValues = new String[count];
            cp.rawKind = new byte[count];
            cp.rawBits = new long[count];
            cp.refA = new int[count];
            cp.refB = new int[count];
            for (int i = 1; i < count; i++) {
                int tag = in.readUnsignedByte();
                cp.tags[i] = tag;
                switch (tag) {
                    case 1:
                        cp.utf8[i] = in.readUTF();
                        break;
                    case 3: {
                        int v = in.readInt();
                        cp.rawKind[i] = 'I';
                        cp.rawBits[i] = v;
                        cp.constValues[i] = "I" + v;
                        break;
                    }
                    case 4: {
                        int v = in.readInt();
                        cp.rawKind[i] = 'F';
                        cp.rawBits[i] = v & 0xffffffffL;
                        cp.constValues[i] = "F" + Integer.toHexString(v);
                        break;
                    }
                    case 5: {
                        long v = in.readLong();
                        cp.rawKind[i] = 'J';
                        cp.rawBits[i] = v;
                        cp.constValues[i] = "J" + v;
                        i++;
                        break;
                    }
                    case 6: {
                        long v = in.readLong();
                        cp.rawKind[i] = 'D';
                        cp.rawBits[i] = v;
                        cp.constValues[i] = "D" + Long.toHexString(v);
                        i++;
                        break;
                    }
                    case 7:
                        cp.classNameIdx[i] = in.readUnsignedShort();
                        break;
                    case 8:
                        cp.stringIdx[i] = in.readUnsignedShort();
                        break;
                    case 9: case 10: case 11: case 12:
                        cp.refA[i] = in.readUnsignedShort();
                        cp.refB[i] = in.readUnsignedShort();
                        break;
                    case 15:
                        in.readUnsignedByte();
                        in.readUnsignedShort();
                        break;
                    case 16:
                        in.readUnsignedShort();
                        break;
                    case 17: case 18:
                        in.readUnsignedShort();
                        in.readUnsignedShort();
                        break;
                    case 19: case 20:
                        in.readUnsignedShort();
                        break;
                    default:
                        throw new IOException("Unknown constant pool tag " + tag + " at index " + i);
                }
            }
            return cp;
        }

        String utf8(int idx) throws IOException {
            if (idx <= 0 || idx >= utf8.length || utf8[idx] == null) {
                throw new IOException("Bad UTF8 constant index " + idx);
            }
            return utf8[idx];
        }

        String className(int idx) throws IOException {
            if (idx <= 0 || idx >= tags.length || tags[idx] != 7) {
                throw new IOException("Bad Class constant index " + idx);
            }
            return utf8(classNameIdx[idx]);
        }

        String constValue(int idx) throws IOException {
            if (idx <= 0 || idx >= tags.length) throw new IOException("Bad constant index " + idx);
            if (tags[idx] == 3 || tags[idx] == 4 || tags[idx] == 5 || tags[idx] == 6) return constValues[idx];
            if (tags[idx] == 8) return "s:" + utf8(stringIdx[idx]);
            throw new IOException("Unexpected constant tag " + tags[idx] + " as value at " + idx);
        }
    }

    static final class SmallIn {
        private final byte[] b;
        private int p;
        SmallIn(byte[] b) { this.b = b; }
        int u1() throws IOException {
            if (p >= b.length) throw new EOFException("annotation data truncated");
            return b[p++] & 0xff;
        }
        int u2() throws IOException {
            int hi = u1();
            int lo = u1();
            return (hi << 8) | lo;
        }
    }

    /** Convenience for listing strings from parse failures. */
    public static ClassFile tryParse(byte[] bytes) {
        try {
            return parse(bytes);
        } catch (Exception e) {
            return null;
        }
    }

    public String debugSummary() {
        return name + " super=" + superName + " interfaces=" + interfaces + " fields=" + fields.size() + " methods=" + methods.size();
    }

    static String utf8OrEmpty(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }
}
