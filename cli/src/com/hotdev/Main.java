package com.hotdev;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;
import java.util.LinkedHashMap;
import java.util.Map;

public final class Main {
    public static final String VERSION = "1.0.0";

    public static void main(String[] args) {
        try {
            System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.out), true, "UTF-8"));
            System.setErr(new PrintStream(new FileOutputStream(FileDescriptor.err), true, "UTF-8"));
        } catch (UnsupportedEncodingException ignored) {}
        int code = run(args);
        System.exit(code);
    }

    private static int run(String[] args) {
        if (args.length == 1 && ("--version".equals(args[0]) || "-V".equals(args[0]))) {
            System.out.println("{\"ok\":true,\"name\":\"hotdev\",\"version\":\"" + VERSION + "\"}");
            return 0;
        }
        if (args.length == 1 && ("--help".equals(args[0]) || "-h".equals(args[0]))) {
            System.out.print(usage());
            return 0;
        }
        Options opts;
        try {
            opts = Options.parse(args);
        } catch (Exception e) {
            printError(new HotdevException(2, "Bad arguments: " + e.getMessage()));
            return 2;
        }
        String command = opts.command;
        if (command == null || command.isEmpty() || "help".equals(command) || "--help".equals(command)) {
            System.out.print(usage());
            return command == null || command.isEmpty() ? 2 : 0;
        }
        if ("version".equals(command) || "--version".equals(command)) {
            System.out.println("{\"ok\":true,\"name\":\"hotdev\",\"version\":\"" + VERSION + "\"}");
            return 0;
        }
        try {
            String rootPath = opts.get("project", System.getProperty("user.dir"));
            File root = new File(rootPath);
            if (!root.isDirectory()) {
                throw new HotdevException(2, "Project directory not found: " + root.getAbsolutePath());
            }
            ProjectConfig cfg = ProjectConfig.load(root, opts);
            if (!cfg.isUsable()) {
                throw new HotdevException(2, "Module directory not found: " + cfg.moduleDir);
            }
            Hotdev.Outcome out = Hotdev.execute(command, cfg, opts);
            if (out.raw != null) System.out.print(out.raw);
            else if (out.json != null) System.out.println(Json.stringify(out.json));
            return out.exit;
        } catch (HotdevException e) {
            printError(e);
            return e.exitCode;
        } catch (Throwable t) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("ok", false);
            m.put("status", "internal_error");
            m.put("error", t.toString());
            m.put("detail", Util.truncate(Util.stackTrace(t), 4000));
            System.out.println(Json.stringify(m));
            return 5;
        }
    }

    private static void printError(HotdevException e) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("ok", false);
        m.put("status", e.extra.get("status") == null ? "error" : e.extra.get("status"));
        m.put("error", e.getMessage());
        for (Map.Entry<String, Object> en : e.extra.entrySet()) {
            if ("status".equals(en.getKey())) continue;
            if (!m.containsKey(en.getKey())) m.put(en.getKey(), en.getValue());
        }
        m.put("exitCode", e.exitCode);
        System.out.println(Json.stringify(m));
    }

    private static String usage() {
        return "hotdev " + VERSION + " - hot reload for Java/Spring local development\n"
                + "\n"
                + "Usage: hotdev <command> [options]\n"
                + "\n"
                + "Commands:\n"
                + "  doctor    Inspect project/toolchain and recommend a layer (L1/L2/L3)\n"
                + "  setup     Install/register JBR and HotSwapAgent under ~/.hotdev/tools\n"
                + "  start     Compile, publish, launch app with the best layer, verify reload channel\n"
                + "  apply     Compile and hot-publish incremental changes to the running app\n"
                + "  restart   Restart the session process (picks up structural/resource changes)\n"
                + "  stop      Stop the session process\n"
                + "  status    Show session state (JSON)\n"
                + "  logs      Show app logs (--lines N, --err, --agent, --stream)\n"
                + "  verify    Health check process/port/agent and optional --url/--expect\n"
                + "\n"
                + "Common options:\n"
                + "  --project <dir>        Project root (default: current directory)\n"
                + "  --module <dir>         Module path relative to project root\n"
                + "  --layer auto|L1|L2|L3  Force layer (default: auto)\n"
                + "  --allow-experimental   Allow experimental layer combos\n"
                + "  --main-class <fqcn>    Override main class detection\n"
                + "  --java-home <dir>      Runtime JDK for L2/L3 and build\n"
                + "  --build-java-home <dir> JDK used only for Maven/Gradle compilation\n"
                + "  --jbr-home <dir>       JBR home for L1\n"
                + "  --hsa-jar <path>       HotSwapAgent jar for L1\n"
                + "  --port <n>             Force --server.port=<n>\n"
                + "  --context-path <path>  Override context path detection\n"
                + "  --health-url <url>     Health URL used by verify\n"
                + "  --ready-pattern <re>   Custom startup ready regex on app log\n"
                + "  --jvm-arg <arg>        Extra JVM arg (repeatable)\n"
                + "  --program-arg <arg>    Extra program arg (repeatable)\n"
                + "  --maven-arg <arg>      Extra Maven arg (repeatable)\n"
                + "  --extra-classpath <p>  Extra classpath entry (repeatable)\n"
                + "  --auto-restart         apply: auto restart when hot swap is impossible\n"
                + "  --build                restart: compile before restarting\n"
                + "  --force                apply: ignore dirty-session guard\n"
                + "\n"
                + "Exit codes: 0 ok, 2 usage/config/unsupported, 3 compile/start/verify failure,\n"
                + "            4 restart_required/partial, 5 lock/state error\n";
    }
}
