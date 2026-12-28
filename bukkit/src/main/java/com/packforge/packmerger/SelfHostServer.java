package com.packforge.packmerger;

import com.sun.net.httpserver.HttpServer;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Logger;

/**
 * Embedded lightweight HTTP server serving {@code /pack.zip} with ETag/304 caching and HEAD support.
 */
public final class SelfHostServer {

    private record HostedPack(byte[] bytes, String sha1Hex) {}

    private final Logger logger;
    private volatile HostedPack hostedPack;
    private HttpServer server;
    private ExecutorService executor;

    public SelfHostServer(Logger logger) {
        this.logger = logger;
    }

    public synchronized boolean publish(String bindHost, int port, Path zipPath, String sha1Hex) {
        try {
            HostedPack pack = new HostedPack(Files.readAllBytes(zipPath), sha1Hex);
            if (this.server == null) {
                HttpServer http = HttpServer.create(new InetSocketAddress(bindHost, port), 0);
                ExecutorService exec = Executors.newFixedThreadPool(4, r -> {
                    Thread t = new Thread(r, "PackForge-HTTP");
                    t.setDaemon(true);
                    return t;
                });
                http.setExecutor(exec);
                http.createContext("/pack.zip", exchange -> {
                    HostedPack current = this.hostedPack;
                    if (current == null || current.bytes().length == 0) {
                        exchange.sendResponseHeaders(503, -1);
                        exchange.close();
                        return;
                    }
                    String etag = "\"" + current.sha1Hex() + "\"";
                    String ifNoneMatch = exchange.getRequestHeaders().getFirst("If-None-Match");
                    if (ifNoneMatch != null) {
                        String trimmed = ifNoneMatch.trim();
                        if (etag.equals(trimmed) || "*".equals(trimmed)) {
                            exchange.getResponseHeaders().set("ETag", etag);
                            exchange.getResponseHeaders().set("Cache-Control", "public, max-age=3600");
                            exchange.sendResponseHeaders(304, -1);
                            exchange.close();
                            return;
                        }
                    }
                    String remote = exchange.getRemoteAddress() != null && exchange.getRemoteAddress().getAddress() != null
                            ? exchange.getRemoteAddress().getAddress().getHostAddress()
                            : "unknown";
                    exchange.getResponseHeaders().set("Content-Type", "application/zip");
                    exchange.getResponseHeaders().set("Content-Length", String.valueOf(current.bytes().length));
                    exchange.getResponseHeaders().set("ETag", etag);
                    exchange.getResponseHeaders().set("Cache-Control", "public, max-age=3600");
                    exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
                    if ("HEAD".equalsIgnoreCase(exchange.getRequestMethod())) {
                        exchange.sendResponseHeaders(200, -1);
                        exchange.close();
                        return;
                    }
                    String shortSha = current.sha1Hex().length() >= 8 ? current.sha1Hex().substring(0, 8) : current.sha1Hex();
                    this.logger.info("[SelfHost] GET /pack.zip (" + current.bytes().length + " B, sha1=" + shortSha + ") -> " + remote);
                    exchange.sendResponseHeaders(200, current.bytes().length);
                    try (OutputStream body = exchange.getResponseBody()) {
                        body.write(current.bytes());
                    }
                });
                http.createContext("/", exchange -> {
                    HostedPack current = this.hostedPack;
                    String shortSha = (current != null && current.sha1Hex().length() >= 8)
                            ? current.sha1Hex().substring(0, 8)
                            : "none";
                    byte[] body = ("PackForge HTTP OK (sha1=" + shortSha + ")\n").getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
                    exchange.sendResponseHeaders(200, body.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(body);
                    }
                });
                http.start();
                this.server = http;
                this.executor = exec;
                this.logger.info("[PackForge] SelfHost HTTP listening at http://" + bindHost + ":" + port + "/pack.zip");
            }
            this.hostedPack = pack;
            return true;
        } catch (Exception ex) {
            this.logger.warning("[PackForge] Failed to start SelfHost HTTP: " + ex.getMessage());
            return false;
        }
    }

    public synchronized void stop() {
        if (this.server != null) {
            this.server.stop(0);
            this.server = null;
        }
        if (this.executor != null) {
            this.executor.shutdownNow();
            this.executor = null;
        }
        this.hostedPack = null;
    }
}
