package dev.apphub.runner.execution;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * A real HTTP health endpoint as a child process: the JDK's single-file source launcher runs a tiny
 * loopback server that answers 200 on the frozen path. Tests use it as the process a start plan really
 * spawns, so a switchover is exercised against an answering service instead of a stub.
 */
final class TestHealthServer {

    private TestHealthServer() {
    }

    /** The launcher every start plan uses: the java binary of this test run, as an absolute path. */
    static String javaExecutable() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    /** Writes the single-file server source under the given directory and returns its absolute path. */
    static Path writeSource(Path directory) {
        try {
            Path source = directory.resolve("HealthServer.java");
            Files.writeString(source, SOURCE);
            return source;
        } catch (IOException unreadable) {
            throw new IllegalStateException("Unable to write the health server source", unreadable);
        }
    }

    /** The start-plan arguments for one server: source file, port and the registered health path. */
    static List<String> args(Path source, int port, String healthPath) {
        return List.of(source.toString(), Integer.toString(port), healthPath);
    }

    private static final String SOURCE = """
            import com.sun.net.httpserver.HttpServer;
            import java.io.OutputStream;
            import java.net.InetSocketAddress;

            public class HealthServer {
                public static void main(String[] args) throws Exception {
                    int port = Integer.parseInt(args[0]);
                    String path = args[1];
                    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
                    server.createContext(path, exchange -> {
                        byte[] body = "ok".getBytes();
                        exchange.sendResponseHeaders(200, body.length);
                        try (OutputStream response = exchange.getResponseBody()) {
                            response.write(body);
                        }
                    });
                    server.start();
                }
            }
            """;
}
