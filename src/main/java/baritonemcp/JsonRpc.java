package baritonemcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

public final class JsonRpc {
    public static final String SERVER_NAME = "baritone-mcp";
    public static final String SERVER_VERSION = "1.1.0";
    private static final String LATEST_PROTOCOL = "2025-06-18";
    private static final String[] SUPPORTED_PROTOCOLS = {"2024-11-05", "2025-03-26", "2025-06-18"};

    private JsonRpc() {
    }

    public static JsonObject handle(JsonObject request) {
        JsonElement id = request.get("id");
        boolean notification = id == null || id.isJsonNull();
        try {
            if (!"2.0".equals(Json.string(request, "jsonrpc", ""))) {
                return notification ? null : error(id, -32600, "Invalid Request");
            }
            JsonElement methodElement = request.get("method");
            if (methodElement == null || !methodElement.isJsonPrimitive() || !methodElement.getAsJsonPrimitive().isString()) {
                return notification ? null : error(id, -32600, "Invalid Request");
            }
            String method = methodElement.getAsString();
            JsonObject params = objectParam(request);
            switch (method) {
                case "initialize":
                    return notification ? null : result(id, initialize(params));
                case "notifications/initialized":
                case "notifications/cancelled":
                case "notifications/progress":
                case "notifications/roots/list_changed":
                    return null;
                case "ping":
                    return notification ? null : result(id, new JsonObject());
                case "tools/list":
                    return notification ? null : result(id, listTools());
                case "tools/call":
                    return notification ? null : callTool(id, params);
                case "resources/list":
                    return notification ? null : result(id, emptyList("resources"));
                case "resources/templates/list":
                    return notification ? null : result(id, emptyList("resourceTemplates"));
                case "prompts/list":
                    return notification ? null : result(id, emptyList("prompts"));
                default:
                    return notification ? null : error(id, -32601, "Method not found: " + method);
            }
        } catch (IllegalArgumentException exception) {
            return notification ? null : error(id, -32602, message(exception));
        } catch (Throwable throwable) {
            Log.error("JSON-RPC request failed", throwable);
            return notification ? null : error(id, -32603, message(throwable));
        }
    }

    public static JsonObject error(JsonElement id, int code, String message) {
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        response.add("id", id == null ? JsonNull.INSTANCE : id);
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("message", message);
        response.add("error", error);
        return response;
    }

    private static JsonObject initialize(JsonObject params) {
        String requested = Json.string(params, "protocolVersion", LATEST_PROTOCOL);
        String protocol = LATEST_PROTOCOL;
        for (String supported : SUPPORTED_PROTOCOLS) {
            if (supported.equals(requested)) {
                protocol = supported;
                break;
            }
        }
        JsonObject tools = new JsonObject();
        tools.addProperty("listChanged", false);
        JsonObject capabilities = new JsonObject();
        capabilities.add("tools", tools);
        JsonObject serverInfo = new JsonObject();
        serverInfo.addProperty("name", SERVER_NAME);
        serverInfo.addProperty("version", SERVER_VERSION);
        JsonObject result = new JsonObject();
        result.addProperty("protocolVersion", protocol);
        result.add("capabilities", capabilities);
        result.add("serverInfo", serverInfo);
        result.addProperty("instructions", "Controls the Baritone pathfinding mod in Minecraft. Call get_status to inspect the player and pathing state. Call execute_command with Baritone commands such as goto 100 64 -200, mine diamond_ore, farm, build, follow Steve, explore 500, or stop. Use the other tools to craft, smelt, equip, eat, place, interact and fight; they only work in single-player by default. Turn on set_guard before dangerous work and use wait to follow long jobs. Use get_settings and set_setting to read or change gameplay behavior settings. Visual, camera, chat, rendering, and anti-cheat settings are intentionally unavailable.");
        return result;
    }

    private static JsonObject listTools() {
        JsonObject result = new JsonObject();
        result.add("tools", BaritoneTools.toolDefinitions());
        return result;
    }

    private static JsonObject callTool(JsonElement id, JsonObject params) {
        String name = Json.string(params, "name", "");
        if (name.isBlank()) {
            return error(id, -32602, "Tool name is required");
        }
        JsonObject arguments = new JsonObject();
        JsonElement argumentsElement = params.get("arguments");
        if (argumentsElement != null && argumentsElement.isJsonObject()) {
            arguments = argumentsElement.getAsJsonObject();
        }
        try {
            JsonObject output = BaritoneTools.call(name, arguments);
            JsonObject content = new JsonObject();
            JsonArray blocks = new JsonArray();
            JsonObject text = new JsonObject();
            text.addProperty("type", "text");
            text.addProperty("text", Json.GSON.toJson(output));
            blocks.add(text);
            content.add("content", blocks);
            content.add("structuredContent", output);
            content.addProperty("isError", false);
            return result(id, content);
        } catch (Throwable throwable) {
            Log.warn("Tool " + name + " failed: " + message(throwable));
            JsonObject content = new JsonObject();
            JsonArray blocks = new JsonArray();
            JsonObject text = new JsonObject();
            text.addProperty("type", "text");
            text.addProperty("text", "Error: " + message(throwable));
            blocks.add(text);
            content.add("content", blocks);
            content.addProperty("isError", true);
            return result(id, content);
        }
    }

    private static JsonObject result(JsonElement id, JsonObject value) {
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        response.add("id", id == null ? JsonNull.INSTANCE : id);
        response.add("result", value);
        return response;
    }

    private static JsonObject emptyList(String name) {
        JsonObject result = new JsonObject();
        result.add(name, new JsonArray());
        return result;
    }

    private static JsonObject objectParam(JsonObject request) {
        JsonElement params = request.get("params");
        if (params != null && params.isJsonObject()) {
            return params.getAsJsonObject();
        }
        return new JsonObject();
    }

    private static String message(Throwable throwable) {
        if (throwable == null) {
            return "Unknown error";
        }
        String text = throwable.getMessage();
        if (text != null && !text.isBlank()) {
            return text;
        }
        Throwable cause = throwable;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        text = cause.getMessage();
        if (text == null || text.isBlank()) {
            return cause.getClass().getSimpleName();
        }
        return text;
    }
}
