package blood;

import com.intellij.openapi.Disposable;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.UUID;

/** The browser sees only a fixed set of in-memory assets, never a filesystem path. */
final class PreviewHost implements Disposable {
    private final HttpServer server;
    final String url;

    PreviewHost(Map<String, byte[]> assets) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        String base = "/" + UUID.randomUUID() + "/";
        String host = "127.0.0.1:" + server.getAddress().getPort();
        url = "http://" + host + base + "index.html";
        server.createContext(base, request -> {
            try (request) {
                String file = request.getRequestURI().getRawPath().substring(base.length());
                byte[] bytes = assets.get(file);
                if (!"GET".equals(request.getRequestMethod()) || !host.equals(request.getRequestHeaders().getFirst("Host"))
                        || bytes == null) {
                    request.sendResponseHeaders(404, -1);
                    return;
                }
                var headers = request.getResponseHeaders();
                headers.set("Content-Type", switch (file) {
                    case "index.html" -> "text/html;charset=utf-8";
                    case "surface.wasm" -> "application/wasm";
                    case "ui.wgsl" -> "text/plain";
                    default -> "text/javascript";
                });
                headers.set("Cache-Control", "no-store");
                headers.set("Referrer-Policy", "no-referrer");
                headers.set("Content-Security-Policy", "default-src 'none'; script-src 'self' 'wasm-unsafe-eval'; " +
                    "connect-src 'self'; style-src 'unsafe-inline'; frame-ancestors 'none'");
                request.sendResponseHeaders(200, bytes.length);
                request.getResponseBody().write(bytes);
            }
        });
        server.start();
    }

    public void dispose() { server.stop(0); }
}
