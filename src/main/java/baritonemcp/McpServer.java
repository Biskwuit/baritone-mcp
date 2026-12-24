package baritonemcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class McpServer {
    public static final McpServer INSTANCE = new McpServer();
    private static final int MAX_BODY_BYTES = 1 << 20;

    private final Map<String, SseSession> sseSessions = new ConcurrentHashMap<>();
    private final Map<String, Boolean> httpSessions = new ConcurrentHashMap<>();
    private volatile HttpServer server;
    private volatile ExecutorService executor;
    private volatile McpConfig config;

    private McpServer() {
    }

    public synchronized void start() {
        if (server != null) {
            return;
        }
        config = McpConfig.load();
        if (!config.enabled) {
            Log.info("Baritone MCP is disabled in baritone-mcp.json");
            return;
        }
        try {
            HttpServer created = HttpServer.create(new InetSocketAddress(config.host, config.port), 0);
            created.createContext("/mcp", this::handleMcp);
            created.createContext("/sse", this::handleLegacySse);
            created.createContext("/message", this::handleLegacyMessage);
            created.createContext("/health", this::handleHealth);
            ExecutorService pool = Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "BaritoneMCP-HTTP");
                thread.setDaemon(true);
                return thread;
            });
            created.setExecutor(pool);
            created.start();
            server = created;
            executor = pool;
            Log.info("Baritone MCP listening on http://" + config.host + ":" + config.port + "/mcp");
        } catch (Exception exception) {
            Log.error("Unable to start Baritone MCP on " + config.host + ":" + config.port, exception);
        }
    }

    public synchronized void stop() {
        HttpServer current = server;
        if (current != null) {
            current.stop(0);
            server = null;
        }
        ExecutorService pool = executor;
        if (pool != null) {
            pool.shutdownNow();
            executor = null;
        }
        for (SseSession session : sseSessions.values()) {
            session.close();
        }
        sseSessions.clear();
        httpSessions.clear();
    }

    private void handleMcp(HttpExchange exchange) throws IOException {
        if (!authorized(exchange, true)) {
            return;
        }
        String method = exchange.getRequestMethod();
        if ("GET".equalsIgnoreCase(method)) {
            if (!acceptsSse(exchange)) {
                respondEmpty(exchange, 405);
                return;
            }
            openStream(exchange, null);
            return;
        }
        if ("DELETE".equalsIgnoreCase(method)) {
            String sessionId = exchange.getRequestHeaders().getFirst("Mcp-Session-Id");
            if (sessionId != null) {
                httpSessions.remove(sessionId);
            }
            respondEmpty(exchange, 204);
            return;
        }
        if (!"POST".equalsIgnoreCase(method)) {
            respondJson(exchange, 405, JsonRpc.error(null, -32600, "Method not allowed"));
            return;
        }
        String body;
        try {
            body = readBody(exchange);
        } catch (IOException exception) {
            respondJson(exchange, 400, JsonRpc.error(null, -32700, "Unable to read request body"));
            return;
        }
        JsonElement payload;
        try {
            payload = JsonParser.parseString(body);
        } catch (RuntimeException exception) {
            respondJson(exchange, 200, JsonRpc.error(null, -32700, "Parse error"));
            return;
        }
        if (containsInitialize(payload)) {
            String sessionId = UUID.randomUUID().toString();
            httpSessions.put(sessionId, Boolean.TRUE);
            exchange.getResponseHeaders().set("Mcp-Session-Id", sessionId);
        }
        List<JsonObject> responses = process(payload);
        if (responses.isEmpty()) {
            respondEmpty(exchange, 202);
            return;
        }
        JsonElement output = responses.size() == 1 ? responses.get(0) : toArray(responses);
        if (acceptsSse(exchange)) {
            respondSse(exchange, output);
        } else {
            respondJson(exchange, 200, output);
        }
    }

    private void handleLegacySse(HttpExchange exchange) throws IOException {
        if (!authorized(exchange, true)) {
            return;
        }
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            respondEmpty(exchange, 405);
            return;
        }
        String sessionId = UUID.randomUUID().toString();
        openStream(exchange, sessionId);
    }

    private void handleLegacyMessage(HttpExchange exchange) throws IOException {
        if (!authorized(exchange, true)) {
            return;
        }
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            respondEmpty(exchange, 405);
            return;
        }
        String sessionId = queryParameter(exchange.getRequestURI().getRawQuery(), "sessionId");
        SseSession session = sessionId == null ? null : sseSessions.get(sessionId);
        if (session == null) {
            respondJson(exchange, 404, JsonRpc.error(null, -32600, "Unknown or expired session"));
            return;
        }
        JsonElement payload;
        try {
            payload = JsonParser.parseString(readBody(exchange));
        } catch (RuntimeException exception) {
            respondJson(exchange, 400, JsonRpc.error(null, -32700, "Parse error"));
            return;
        }
        for (JsonObject response : process(payload)) {
            try {
                session.send("message", Json.GSON.toJson(response));
            } catch (IOException exception) {
                break;
            }
        }
        respondEmpty(exchange, 202);
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        if (!authorized(exchange, false)) {
            return;
        }
        JsonObject health = new JsonObject();
        health.addProperty("status", "ok");
        health.addProperty("server", JsonRpc.SERVER_NAME);
        health.addProperty("version", JsonRpc.SERVER_VERSION);
        health.addProperty("baritoneInitialized", BaritoneBridge.isInitialized());
        health.addProperty("transport", "http");
        health.addProperty("endpoint", "/mcp");
        health.addProperty("legacySseEndpoint", "/sse");
        respondJson(exchange, 200, health);
    }

    private void openStream(HttpExchange exchange, String legacySessionId) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache, no-transform");
        exchange.getResponseHeaders().set("Connection", "keep-alive");
        exchange.getResponseHeaders().set("X-Accel-Buffering", "no");
        exchange.sendResponseHeaders(200, 0);
        String sessionId = legacySessionId == null ? UUID.randomUUID().toString() : legacySessionId;
        SseSession session = new SseSession(exchange, sessionId);
        if (legacySessionId != null) {
            sseSessions.put(sessionId, session);
        }
        try {
            if (legacySessionId != null) {
                session.send("endpoint", "/message?sessionId=" + sessionId);
            } else {
                session.comment("connected");
            }
            while (session.isOpen()) {
                try {
                    Thread.sleep(15000L);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    break;
                }
                session.comment("keepalive");
            }
        } catch (IOException exception) {
            Log.info("SSE stream closed: " + exception.getMessage());
        } finally {
            if (legacySessionId != null) {
                sseSessions.remove(sessionId, session);
            }
            session.close();
        }
    }

    private List<JsonObject> process(JsonElement payload) {
        List<JsonObject> responses = new ArrayList<>();
        if (payload == null || payload.isJsonNull()) {
            responses.add(JsonRpc.error(null, -32600, "Invalid Request"));
            return responses;
        }
        if (payload.isJsonArray()) {
            JsonArray batch = payload.getAsJsonArray();
            if (batch.isEmpty()) {
                responses.add(JsonRpc.error(null, -32600, "Invalid Request"));
                return responses;
            }
            for (JsonElement element : batch) {
                if (element == null || !element.isJsonObject()) {
                    responses.add(JsonRpc.error(null, -32600, "Invalid Request"));
                    continue;
                }
                JsonObject response = JsonRpc.handle(element.getAsJsonObject());
                if (response != null) {
                    responses.add(response);
                }
            }
            return responses;
        }
        if (!payload.isJsonObject()) {
            responses.add(JsonRpc.error(null, -32600, "Invalid Request"));
            return responses;
        }
        JsonObject response = JsonRpc.handle(payload.getAsJsonObject());
        if (response != null) {
            responses.add(response);
        }
        return responses;
    }

    private boolean containsInitialize(JsonElement payload) {
        if (payload == null) {
            return false;
        }
        if (payload.isJsonArray()) {
            for (JsonElement element : payload.getAsJsonArray()) {
                if (isInitialize(element)) {
                    return true;
                }
            }
            return false;
        }
        return isInitialize(payload);
    }

    private boolean isInitialize(JsonElement element) {
        if (element == null || !element.isJsonObject()) {
            return false;
        }
        return "initialize".equals(Json.string(element.getAsJsonObject(), "method", ""));
    }

    private JsonArray toArray(List<JsonObject> responses) {
        JsonArray array = new JsonArray();
        for (JsonObject response : responses) {
            array.add(response);
        }
        return array;
    }

    private boolean acceptsSse(HttpExchange exchange) {
        String accept = exchange.getRequestHeaders().getFirst("Accept");
        if (accept == null) {
            return false;
        }
        String normalized = accept.toLowerCase();
        return normalized.contains("text/event-stream") && !normalized.contains("application/json");
    }

    private void respondJson(HttpExchange exchange, int status, JsonElement body) throws IOException {
        byte[] bytes = Json.GSON.toJson(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private void respondSse(HttpExchange exchange, JsonElement body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache, no-transform");
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream output = exchange.getResponseBody()) {
            String data = Json.GSON.toJson(body);
            output.write(("event: message\ndata: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
            output.flush();
        }
    }

    private void respondEmpty(HttpExchange exchange, int status) throws IOException {
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
    }

    /**
     * Rejects web pages (they always send an Origin on cross-site requests, and a foreign Host
     * when using DNS rebinding) and any client that does not know the token.
     */
    private boolean authorized(HttpExchange exchange, boolean tokenRequired) throws IOException {
        if (exchange.getRequestHeaders().containsKey("Origin") || !knownHost(exchange.getRequestHeaders().getFirst("Host"))) {
            respondEmpty(exchange, 403);
            return false;
        }
        if (!tokenRequired) {
            return true;
        }
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        byte[] given = (header == null ? "" : header).getBytes(StandardCharsets.UTF_8);
        byte[] expected = ("Bearer " + config.token).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(given, expected)) {
            respondEmpty(exchange, 401);
            return false;
        }
        return true;
    }

    private boolean knownHost(String header) {
        if (header == null) {
            return false;
        }
        String name = header.replaceFirst(":\\d+$", "");
        return name.equalsIgnoreCase("localhost") || name.equals("127.0.0.1") || name.equals("[::1]")
                || name.equalsIgnoreCase(config.host);
    }

    private String readBody(HttpExchange exchange) throws IOException {
        try (InputStream input = exchange.getRequestBody()) {
            byte[] bytes = input.readNBytes(MAX_BODY_BYTES + 1);
            if (bytes.length > MAX_BODY_BYTES) {
                throw new IOException("Request body is too large");
            }
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private String queryParameter(String query, String name) {
        if (query == null || query.isBlank()) {
            return null;
        }
        for (String pair : query.split("&")) {
            int separator = pair.indexOf('=');
            if (separator < 0) {
                continue;
            }
            String key = URLDecoder.decode(pair.substring(0, separator), StandardCharsets.UTF_8);
            if (name.equals(key)) {
                return URLDecoder.decode(pair.substring(separator + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static final class SseSession {
        private final HttpExchange exchange;
        private final OutputStream output;
        private final String id;
        private volatile boolean open = true;

        private SseSession(HttpExchange exchange, String id) throws IOException {
            this.exchange = exchange;
            this.output = exchange.getResponseBody();
            this.id = id;
        }

        private String id() {
            return id;
        }

        private boolean isOpen() {
            return open;
        }

        private synchronized void send(String event, String data) throws IOException {
            if (!open) {
                throw new IOException("SSE session is closed");
            }
            StringBuilder builder = new StringBuilder();
            builder.append("event: ").append(event).append('\n');
            for (String line : data.split("\n", -1)) {
                builder.append("data: ").append(line).append('\n');
            }
            builder.append('\n');
            output.write(builder.toString().getBytes(StandardCharsets.UTF_8));
            output.flush();
        }

        private synchronized void comment(String text) throws IOException {
            if (!open) {
                throw new IOException("SSE session is closed");
            }
            output.write((": " + text + "\n\n").getBytes(StandardCharsets.UTF_8));
            output.flush();
        }

        private void close() {
            open = false;
            try {
                output.close();
            } catch (IOException ignored) {
            }
        }
    }
}
