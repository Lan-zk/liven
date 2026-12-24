package com.liven;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Simple command line parser: first non-flag token is the command; --key value / --key=value / --flag. */
public final class Options {
    private static final Set<String> REPEATABLE = new HashSet<String>(Arrays.asList(
            "maven-arg", "jvm-arg", "program-arg", "extra-classpath", "verify-command", "watch-path"
    ));

    public String command;
    public final Map<String, String> values = new LinkedHashMap<String, String>();
    public final Map<String, List<String>> multi = new LinkedHashMap<String, List<String>>();
    public final List<String> positional = new ArrayList<String>();
    public final List<String> rawArgs = new ArrayList<String>();

    public static Options parse(String[] args) {
        Options o = new Options();
        o.rawArgs.addAll(Arrays.asList(args));
        int i = 0;
        if (args.length > 0 && !args[0].startsWith("--")) {
            o.command = args[0];
            i = 1;
        }
        while (i < args.length) {
            String a = args[i];
            if (a.startsWith("--")) {
                String body = a.substring(2);
                String key;
                String val;
                int eq = body.indexOf('=');
                if (eq >= 0) {
                    key = body.substring(0, eq);
                    val = body.substring(eq + 1);
                } else {
                    key = body;
                    if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                        val = args[++i];
                    } else {
                        val = "true";
                    }
                }
                if (REPEATABLE.contains(key)) {
                    List<String> l = o.multi.get(key);
                    if (l == null) {
                        l = new ArrayList<String>();
                        o.multi.put(key, l);
                    }
                    l.add(val);
                    // also keep last value in values for has()
                    o.values.put(key, val);
                } else {
                    o.values.put(key, val);
                }
            } else {
                o.positional.add(a);
            }
            i++;
        }
        return o;
    }

    public boolean has(String key) {
        return values.containsKey(key) || multi.containsKey(key);
    }

    public String get(String key, String def) {
        String v = values.get(key);
        return v == null ? def : v;
    }

    public String require(String key) {
        String v = values.get(key);
        if (v == null || v.isEmpty()) throw new LivenException(2, "Missing required option --" + key);
        return v;
    }

    public boolean bool(String key) {
        String v = values.get(key);
        if (v == null) return false;
        if ("false".equalsIgnoreCase(v) || "0".equals(v) || "no".equalsIgnoreCase(v)) return false;
        return true;
    }

    public int intValue(String key, int def) {
        String v = values.get(key);
        if (v == null) return def;
        try { return Integer.parseInt(v); } catch (NumberFormatException e) {
            throw new LivenException(2, "Option --" + key + " expects an integer, got: " + v);
        }
    }

    public List<String> list(String key) {
        List<String> out = new ArrayList<String>();
        List<String> vals = multi.get(key);
        if (vals == null) {
            String v = values.get(key);
            if (v == null) return out;
            vals = new ArrayList<String>();
            vals.add(v);
        }
        for (String v : vals) {
            if (v == null || v.isEmpty()) continue;
            for (String s : v.split(",")) {
                if (!s.trim().isEmpty()) out.add(s);
            }
        }
        return out;
    }
}
