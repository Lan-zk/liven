package example;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/** Minimal dependency-free HTTP service for cross-platform smoke tests. */
public class PlainMain {
    static String hello() {
        return "gradle-v1";
    }

    public static void main(String[] args) throws Exception {
        int port = 18092;
        for (String a : args) {
            if (a.startsWith("--server.port=")) {
                port = Integer.parseInt(a.substring("--server.port=".length()));
            }
        }
        final HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/hello", new com.sun.net.httpserver.HttpHandler() {
            public void handle(HttpExchange exchange) throws IOException {
                byte[] body = hello().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                OutputStream out = exchange.getResponseBody();
                out.write(body);
                out.close();
            }
        });
        server.start();
        System.out.println("Plain server started on port " + port);
    }
}
