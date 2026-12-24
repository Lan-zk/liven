package example;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/** Plain HTTP app spread across a Gradle multi-project build. */
public class PlainMain {
    static String hello() {
        return "gradle-multi-" + Core.value();
    }

    public static void main(String[] args) throws Exception {
        int port = 18093;
        for (String a : args) {
            if (a.startsWith("--server.port=")) {
                port = Integer.parseInt(a.substring("--server.port=".length()));
            }
        }
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/hello", new HttpHandler() {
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
