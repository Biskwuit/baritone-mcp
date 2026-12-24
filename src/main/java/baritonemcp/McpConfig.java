package baritonemcp;

import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.HexFormat;
import net.fabricmc.loader.api.FabricLoader;

public final class McpConfig {
    private static volatile McpConfig current;

    public boolean enabled = true;
    public String host = "127.0.0.1";
    public int port = 8080;
    public int requestTimeoutSeconds = 30;
    public boolean allowMultiplayerActions = false;
    public String token = "";

    public static McpConfig current() {
        McpConfig local = current;
        return local == null ? new McpConfig() : local;
    }

    public static McpConfig load() {
        McpConfig config = new McpConfig();
        Path path = FabricLoader.getInstance().getConfigDir().resolve("baritone-mcp.json");
        try {
            JsonObject object = new JsonObject();
            if (Files.exists(path)) {
                object = Json.parseObject(Files.readString(path));
                config.enabled = Json.bool(object, "enabled", config.enabled);
                config.host = Json.string(object, "host", config.host);
                config.port = Json.integer(object, "port", config.port);
                config.requestTimeoutSeconds = Json.integer(object, "requestTimeoutSeconds", config.requestTimeoutSeconds);
                config.allowMultiplayerActions = Json.bool(object, "allowMultiplayerActions", false);
                config.token = Json.string(object, "token", "").trim();
            }
            if (config.token.isEmpty()) {
                config.token = newToken();
                Files.createDirectories(path.getParent());
                object.addProperty("enabled", config.enabled);
                object.addProperty("host", config.host);
                object.addProperty("port", config.port);
                object.addProperty("requestTimeoutSeconds", config.requestTimeoutSeconds);
                object.addProperty("allowMultiplayerActions", config.allowMultiplayerActions);
                object.addProperty("token", config.token);
                Files.writeString(path, Json.GSON.toJson(object));
                try {
                    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
                } catch (UnsupportedOperationException ignored) {
                    // Not a POSIX file system.
                }
            }
        } catch (Exception exception) {
            Log.warn("Unable to read MCP config: " + exception.getMessage());
        }
        if (config.token.isEmpty()) {
            // Never run without a token, even when the config file is unreadable.
            config.token = newToken();
        }
        config.applyOverrides();
        config.sanitize();
        current = config;
        return config;
    }

    private static String newToken() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private void applyOverrides() {
        String value = System.getProperty("baritone.mcp.enabled");
        if (value != null) {
            enabled = Boolean.parseBoolean(value);
        }
        value = System.getProperty("baritone.mcp.host");
        if (value != null && !value.isBlank()) {
            host = value;
        }
        value = System.getProperty("baritone.mcp.port");
        if (value != null) {
            try {
                port = Integer.parseInt(value);
            } catch (NumberFormatException exception) {
                Log.warn("Invalid baritone.mcp.port value: " + value);
            }
        }
    }

    private void sanitize() {
        if (host == null || host.isBlank()) {
            host = "127.0.0.1";
        }
        if (port < 1 || port > 65535) {
            port = 8080;
        }
        if (requestTimeoutSeconds < 1) {
            requestTimeoutSeconds = 30;
        }
    }

    public long timeoutMillis() {
        return requestTimeoutSeconds * 1000L;
    }
}
