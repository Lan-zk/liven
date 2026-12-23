package com.hotdev;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Compares two class files and decides whether the change is method-body-only (L2 safe). */
public final class ClassDiff {
    public static final class Diff {
        public boolean parseOk;
        public boolean compatible; // standard JVM / L2 method-body safe
        public String category = "none";
        public final List<String> reasons = new ArrayList<String>();
        public String oldSummary = "";
        public String newSummary = "";

        public String reasonString() {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < reasons.size(); i++) {
                if (i > 0) sb.append("; ");
                sb.append(reasons.get(i));
            }
            return sb.toString();
        }
    }

    public static Diff compare(byte[] oldBytes, byte[] newBytes) {
        Diff d = new Diff();
        ClassFile a;
        ClassFile b;
        try {
            a = ClassFile.parse(oldBytes);
            b = ClassFile.parse(newBytes);
            d.parseOk = true;
        } catch (Exception e) {
            d.parseOk = false;
            d.category = "parse_error";
            d.reasons.add("class file parse failed: " + e.getMessage());
            return d;
        }
        d.oldSummary = a.debugSummary();
        d.newSummary = b.debugSummary();

        if (!eq(a.name, b.name)) {
            d.reasons.add("class name changed");
            d.category = "hierarchy_change";
        }
        if (!eq(a.superName, b.superName)) {
            d.reasons.add("superclass changed: " + a.superName + " -> " + b.superName);
            d.category = "hierarchy_change";
        }
        if (!sortedEq(a.interfaces, b.interfaces)) {
            d.reasons.add("interfaces changed: " + a.interfaces + " -> " + b.interfaces);
            d.category = "hierarchy_change";
        }
        if (a.access != b.access) {
            d.reasons.add("class modifiers changed: " + a.access + " -> " + b.access);
            if ("none".equals(d.category)) d.category = "structural_change";
        }
        if (!eq(a.annotations, b.annotations)) {
            d.reasons.add("class annotations changed");
            d.category = "annotation_change";
        }

        Map<String, ClassFile.Member> af = members(a.fields);
        Map<String, ClassFile.Member> bf = members(b.fields);
        compareMembers("field", af, bf, d, false);

        Map<String, ClassFile.Member> am = members(a.methods);
        Map<String, ClassFile.Member> bm = members(b.methods);
        compareMembers("method", am, bm, d, true);

        d.compatible = d.reasons.isEmpty();
        if (d.compatible) d.category = "none";
        return d;
    }

    private static void compareMembers(String kind, Map<String, ClassFile.Member> a, Map<String, ClassFile.Member> b,
                                       Diff d, boolean methods) {
        for (Map.Entry<String, ClassFile.Member> e : a.entrySet()) {
            ClassFile.Member o = e.getValue();
            ClassFile.Member n = b.get(e.getKey());
            if (n == null) {
                d.reasons.add(kind + " removed: " + e.getKey());
                if ("none".equals(d.category)) d.category = "structural_change";
                continue;
            }
            if (o.access != n.access) {
                d.reasons.add(kind + " modifiers changed: " + e.getKey() + " " + o.access + " -> " + n.access);
                if ("none".equals(d.category)) d.category = "structural_change";
            }
            if (!eq(o.annotations, n.annotations)) {
                d.reasons.add(kind + " annotations changed: " + e.getKey());
                if ("none".equals(d.category)) d.category = "annotation_change";
            }
            if (!methods && !eq(o.constantValue, n.constantValue)) {
                d.reasons.add("field constant changed: " + e.getKey() + " " + o.constantValue + " -> " + n.constantValue);
                if ("none".equals(d.category)) d.category = "structural_change";
            }
            if (methods && "<clinit>".equals(o.name)) {
                if (!eq(o.codeSha, n.codeSha)) {
                    d.reasons.add("static initializer changed: " + e.getKey());
                    if ("none".equals(d.category)) d.category = "static_initializer_change";
                }
            }
        }
        for (Map.Entry<String, ClassFile.Member> e : b.entrySet()) {
            if (!a.containsKey(e.getKey())) {
                d.reasons.add(kind + " added: " + e.getKey());
                if ("none".equals(d.category)) d.category = "structural_change";
            }
        }
    }

    private static Map<String, ClassFile.Member> members(List<ClassFile.Member> list) {
        Map<String, ClassFile.Member> m = new LinkedHashMap<String, ClassFile.Member>();
        for (ClassFile.Member x : list) {
            // Duplicate name+desc should not happen in valid class files; keep first.
            if (!m.containsKey(x.key())) m.put(x.key(), x);
        }
        return m;
    }

    private static boolean sortedEq(List<String> a, List<String> b) {
        if (a.size() != b.size()) return false;
        String[] x = a.toArray(new String[0]);
        String[] y = b.toArray(new String[0]);
        Arrays.sort(x);
        Arrays.sort(y);
        return Arrays.equals(x, y);
    }

    private static boolean eq(Object a, Object b) {
        return a == null ? b == null : a.equals(b);
    }
}
