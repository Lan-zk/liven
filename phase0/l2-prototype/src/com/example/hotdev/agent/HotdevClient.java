package com.example.hotdev.agent;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

/** Phase 0 client for the java-hot-dev L2 agent prototype. */
public class HotdevClient {

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: status <handshake> | apply <handshake> <rootIndex> <class>...");
            System.exit(2);
        }
        String cmd = args[0];
        Properties hs = new Properties();
        InputStream in = new FileInputStream(args[1]);
        try {
            hs.load(in);
        } finally {
            in.close();
        }
        Socket socket = new Socket("127.0.0.1", Integer.parseInt(hs.getProperty("port")));
        try {
            socket.setSoTimeout(15000);
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            PrintWriter writer = new PrintWriter(
                    new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);
            writer.println("TOKEN " + hs.getProperty("token"));
            int exit = 0;
            if (cmd.equals("status")) {
                writer.println("STATUS");
                String resp = reader.readLine();
                System.out.println(resp == null ? "ERR no response" : resp);
                if (resp == null || !resp.startsWith("OK")) {
                    exit = 1;
                }
            } else if (cmd.equals("apply")) {
                if (args.length < 4) {
                    System.err.println("apply needs rootIndex and class names");
                    System.exit(2);
                }
                int rootIdx = Integer.parseInt(args[2]);
                for (int i = 3; i < args.length; i++) {
                    writer.println("APPLY " + rootIdx + " " + args[i]);
                    String resp = reader.readLine();
                    if (resp == null) {
                        resp = "ERR no response";
                    }
                    System.out.println(args[i] + " => " + resp);
                    if (!resp.startsWith("OK")) {
                        exit = 1;
                    }
                }
            } else {
                System.err.println("unknown command " + cmd);
                exit = 2;
            }
            writer.println("QUIT");
            System.exit(exit);
        } finally {
            socket.close();
        }
    }
}
