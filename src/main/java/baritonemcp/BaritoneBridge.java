package baritonemcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public final class BaritoneBridge {
    private static final Object LOCK = new Object();
    private static final Set<String> BLOCKED_COMMANDS = Set.of("set", "setting", "settings", "reset", "modified", "mod", "baritone", "modifiedsettings");
    private static volatile boolean initialized;
    private static Object primary;
    private static Object commandManager;
    private static Object settings;
    private static Method executeCommand;
    private static Field settingsByName;
    private static Method settingValue;
    private static Method settingSet;
    private static Method settingType;
    private static Method settingName;
    private static Method saveSettings;
    private static Class<?> settingClass;
    private static Class<?> goalClass;

    private BaritoneBridge() {
    }

    public static boolean isInitialized() {
        return initialized;
    }

    private static void ensureReady() throws Exception {
        if (initialized) {
            return;
        }
        synchronized (LOCK) {
            if (initialized) {
                return;
            }
            Class<?> providerType = Class.forName("baritone.api.IBaritoneProvider");
            Object provider = invokeStaticByReturnType("baritone.c", providerType);
            primary = invokeByReturnType(provider, "baritone.d");
            commandManager = invokeByReturnType(primary, "baritone.hm");
            executeCommand = findMethod(commandManager.getClass(), "a", boolean.class, String.class);
            settings = invokeStaticByReturnType("baritone.c", Class.forName("baritone.e"));
            settingClass = Class.forName("baritone.e$b");
            settingsByName = findField(settings.getClass(), "byLowerName", Map.class);
            Class<?> settingsUtil = Class.forName("baritone.em");
            settingValue = findMethod(settingsUtil, "b", String.class, settingClass);
            settingSet = findMethod(settingsUtil, "a", void.class, settings.getClass(), String.class, String.class);
            settingType = findMethod(settingsUtil, "a", String.class, settingClass);
            settingName = findMethod(settingClass, "a", String.class);
            saveSettings = findMethod(settingsUtil, "a", void.class, settings.getClass());
            goalClass = Class.forName("baritone.dy");
            initialized = true;
        }
    }

    private static <T> T onMain(Callable<T> task, long timeoutMillis) throws Exception {
        return MainThread.call(() -> {
            ensureReady();
            return task.call();
        }, timeoutMillis);
    }

    public static JsonObject execute(String rawCommand, long timeoutMillis) throws Exception {
        String command = normalizeCommand(rawCommand);
        if (command.isEmpty()) {
            throw new IllegalArgumentException("Command is empty");
        }
        String firstToken = command.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        if (BLOCKED_COMMANDS.contains(firstToken)) {
            throw new IllegalArgumentException("The Baritone '" + firstToken + "' command is not available over MCP. Use get_settings and set_setting for exposed gameplay settings.");
        }
        if (Set.of("stop", "cancel", "c", "forcecancel").contains(firstToken)) {
            Actions.abort();
        }
        return onMain(() -> {
            boolean accepted;
            try {
                accepted = (Boolean) invoke(executeCommand, commandManager, command);
            } catch (InvocationTargetException exception) {
                throw new IllegalStateException("Baritone command failed: " + message(exception.getCause()), exception.getCause());
            }
            JsonObject result = new JsonObject();
            result.addProperty("command", command);
            result.addProperty("accepted", accepted);
            result.addProperty("message", accepted ? "Command accepted by Baritone" : "Baritone did not recognize or execute the command");
            result.add("status", buildStatus());
            return result;
        }, timeoutMillis);
    }

    /** Runs a command for internal use, without the MCP command policy or a status report. */
    static void command(String command, long timeoutMillis) throws Exception {
        onMain(() -> invoke(executeCommand, commandManager, command), timeoutMillis);
    }

    public static JsonObject status(long timeoutMillis) throws Exception {
        return MainThread.call(BaritoneBridge::buildStatus, timeoutMillis);
    }

    public static JsonObject settings(JsonArray requested, long timeoutMillis) throws Exception {
        return onMain(() -> {
            Map<String, Object> byName = settingsMap();
            JsonArray output = new JsonArray();
            Iterable<String> names = requested == null || requested.isEmpty() ? SettingPolicy.allowedNames() : toStringList(requested);
            for (String name : names) {
                if (!SettingPolicy.isAllowed(name)) {
                    throw new IllegalArgumentException("Setting is not exposed to MCP: " + name);
                }
                Object setting = byName.get(name.toLowerCase(Locale.ROOT));
                if (setting == null) {
                    continue;
                }
                output.add(describeSetting(setting, name));
            }
            JsonObject result = new JsonObject();
            result.add("settings", output);
            result.addProperty("count", output.size());
            return result;
        }, timeoutMillis);
    }

    public static JsonObject setSetting(String name, String value, long timeoutMillis) throws Exception {
        if (!SettingPolicy.isAllowed(name)) {
            throw new IllegalArgumentException("Setting is not exposed to MCP: " + name);
        }
        return onMain(() -> {
            Map<String, Object> byName = settingsMap();
            String normalized = name.toLowerCase(Locale.ROOT);
            Object setting = byName.get(normalized);
            if (setting == null) {
                throw new IllegalArgumentException("Unknown Baritone setting: " + name);
            }
            String canonicalName = (String) invoke(settingName, setting);
            String oldValue = (String) invoke(settingValue, null, setting);
            try {
                invoke(settingSet, null, settings, normalized, value);
            } catch (InvocationTargetException exception) {
                throw new IllegalArgumentException("Invalid value for " + canonicalName + ": " + message(exception.getCause()), exception.getCause());
            }
            String newValue = (String) invoke(settingValue, null, setting);
            invoke(saveSettings, null, settings);
            JsonObject result = new JsonObject();
            result.addProperty("name", canonicalName);
            result.addProperty("oldValue", oldValue);
            result.addProperty("newValue", newValue);
            result.addProperty("changed", !oldValue.equals(newValue));
            return result;
        }, timeoutMillis);
    }

    public static JsonObject commands(long timeoutMillis) throws Exception {
        return onMain(() -> {
            Object registry = invokeByReturnType(commandManager, "baritone.be");
            Stream<?> commandStream = (Stream<?>) invokeByName(registry, "a", Stream.class);
            List<?> commandValues = commandStream.collect(Collectors.toList());
            List<JsonObject> entries = new ArrayList<>();
            for (Object command : commandValues) {
                JsonObject entry = new JsonObject();
                List<?> names = (List<?>) invokeByName(command, "a", List.class);
                List<?> help = (List<?>) invokeByName(command, "b", List.class);
                String description = (String) invokeByName(command, "a", String.class);
                JsonArray nameArray = new JsonArray();
                for (Object name : names) {
                    nameArray.add(String.valueOf(name));
                }
                JsonArray helpArray = new JsonArray();
                for (Object line : help) {
                    helpArray.add(String.valueOf(line));
                }
                entry.add("names", nameArray);
                entry.addProperty("description", description);
                entry.add("help", helpArray);
                entries.add(entry);
            }
            entries.sort(Comparator.comparing((JsonObject entry) -> entry.getAsJsonArray("names").get(0).getAsString()));
            JsonArray output = new JsonArray();
            for (JsonObject entry : entries) {
                output.add(entry);
            }
            JsonObject result = new JsonObject();
            result.add("commands", output);
            result.addProperty("count", output.size());
            return result;
        }, timeoutMillis);
    }

    private static JsonObject buildStatus() throws Exception {
        JsonObject result = new JsonObject();
        Object minecraft = MainThread.minecraft();
        Object player = field(minecraft, "player");
        Object level = field(minecraft, "level");
        result.addProperty("inWorld", player != null && level != null);
        if (player != null) {
            JsonObject position = new JsonObject();
            position.addProperty("x", number(player, "getX"));
            position.addProperty("y", number(player, "getY"));
            position.addProperty("z", number(player, "getZ"));
            result.add("position", position);
            JsonObject health = new JsonObject();
            health.addProperty("current", number(player, "getHealth"));
            health.addProperty("max", number(player, "getMaxHealth"));
            result.add("health", health);
            try {
                Object name = invokeByName(player, "getName", null);
                result.addProperty("player", (String) invokeByName(name, "getString", String.class));
            } catch (Throwable throwable) {
                result.addProperty("player", (String) null);
            }
        }
        if (level != null) {
            try {
                Object dimension = invokeByName(level, "dimension", null);
                String name;
                try {
                    name = invokeByName(dimension, "location", null).toString();
                } catch (Throwable throwable) {
                    name = invokeByName(dimension, "identifier", null).toString();
                }
                result.addProperty("dimension", name);
            } catch (Throwable throwable) {
                result.addProperty("dimension", (String) null);
            }
        }
        try {
            ensureReady();
            Object pathing = invokeByReturnType(primary, "baritone.fc");
            boolean pathingActive = (Boolean) invokeByName(pathing, "a", boolean.class);
            Object goal = invokeByName(pathing, "a", goalClass);
            Object estimate = invokeByName(pathing, "b", Optional.class);
            result.addProperty("baritoneAvailable", true);
            result.addProperty("pathing", pathingActive);
            result.addProperty("goal", goal == null ? null : goal.toString());
            if (estimate instanceof Optional<?> optional && optional.isPresent()) {
                result.addProperty("estimatedTicksToGoal", ((Number) optional.get()).doubleValue());
            } else {
                result.addProperty("estimatedTicksToGoal", (String) null);
            }
            Object control = invokeByReturnType(primary, "baritone.lf");
            Object active = invokeByName(control, "a", Optional.class);
            if (active instanceof Optional<?> optional && optional.isPresent()) {
                Object process = optional.get();
                result.addProperty("activeProcess", (String) invokeByName(process, "a", String.class));
                result.addProperty("activeProcessClass", process.getClass().getSimpleName());
            } else {
                result.addProperty("activeProcess", "INACTIVE");
                result.addProperty("activeProcessClass", (String) null);
            }
            result.add("keySettings", keySettings());
        } catch (Throwable throwable) {
            result.addProperty("baritoneAvailable", false);
            result.addProperty("baritoneError", message(throwable));
        }
        Actions.addStatus(result);
        return result;
    }

    private static JsonObject keySettings() {
        JsonObject values = new JsonObject();
        try {
            Map<String, Object> byName = settingsMap();
            for (String name : SettingPolicy.keyNames()) {
                Object setting = byName.get(name);
                if (setting != null) {
                    values.addProperty((String) invoke(settingName, setting), (String) invoke(settingValue, null, setting));
                }
            }
        } catch (Throwable throwable) {
            values.addProperty("error", message(throwable));
        }
        return values;
    }

    private static JsonObject describeSetting(Object setting, String requestedName) throws Exception {
        JsonObject entry = new JsonObject();
        entry.addProperty("name", (String) invoke(settingName, setting));
        entry.addProperty("value", (String) invoke(settingValue, null, setting));
        entry.addProperty("type", (String) invoke(settingType, null, setting));
        String description = SettingPolicy.description(requestedName);
        if (description != null) {
            entry.addProperty("description", description);
        }
        return entry;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> settingsMap() throws Exception {
        return (Map<String, Object>) settingsByName.get(settings);
    }

    private static List<String> toStringList(JsonArray array) {
        List<String> values = new ArrayList<>();
        for (int index = 0; index < array.size(); index++) {
            values.add(array.get(index).getAsString());
        }
        return values;
    }

    private static String normalizeCommand(String command) {
        String normalized = command == null ? "" : command.trim();
        while (normalized.startsWith("#")) {
            normalized = normalized.substring(1).trim();
        }
        if (normalized.startsWith("/")) {
            normalized = normalized.substring(1).trim();
        }
        if (normalized.toLowerCase(Locale.ROOT).startsWith("baritone ")) {
            normalized = normalized.substring("baritone ".length()).trim();
        }
        return normalized;
    }

    private static Object invokeStaticByReturnType(String className, Class<?> returnType) throws Exception {
        Class<?> type = Class.forName(className);
        for (Method method : type.getDeclaredMethods()) {
            if (Modifier.isStatic(method.getModifiers()) && method.getParameterCount() == 0 && method.getReturnType() == returnType) {
                method.setAccessible(true);
                return method.invoke(null);
            }
        }
        throw new IllegalStateException("Unable to find static accessor " + className + " returning " + returnType.getName());
    }

    private static Object invokeByReturnType(Object target, String returnTypeName) throws Exception {
        Class<?> returnType = Class.forName(returnTypeName);
        for (Method method : target.getClass().getMethods()) {
            if (method.getParameterCount() == 0 && method.getReturnType() == returnType) {
                method.setAccessible(true);
                return method.invoke(target);
            }
        }
        throw new IllegalStateException("Unable to find accessor returning " + returnTypeName + " on " + target.getClass().getName());
    }

    private static Object invokeByName(Object target, String name, Class<?> returnType) throws Exception {
        for (Method method : target.getClass().getMethods()) {
            if (!method.getName().equals(name) || method.getParameterCount() != 0) {
                continue;
            }
            if (returnType != null && method.getReturnType() != returnType) {
                continue;
            }
            method.setAccessible(true);
            return method.invoke(target);
        }
        throw new IllegalStateException("Unable to find method " + name + " on " + target.getClass().getName());
    }

    private static Object invoke(Method method, Object target, Object... arguments) throws Exception {
        method.setAccessible(true);
        return method.invoke(target, arguments);
    }

    private static Method findMethod(Class<?> type, String name, Class<?> returnType, Class<?>... parameterTypes) {
        for (Method method : type.getMethods()) {
            if (!method.getName().equals(name) || method.getParameterCount() != parameterTypes.length) {
                continue;
            }
            if (returnType != null && method.getReturnType() != returnType) {
                continue;
            }
            boolean matches = true;
            Class<?>[] actualTypes = method.getParameterTypes();
            for (int index = 0; index < parameterTypes.length; index++) {
                if (!actualTypes[index].equals(parameterTypes[index])) {
                    matches = false;
                    break;
                }
            }
            if (matches) {
                method.setAccessible(true);
                return method;
            }
        }
        throw new IllegalStateException("Unable to find method " + name + " on " + type.getName());
    }

    private static Field findField(Class<?> type, String name, Class<?> fieldType) {
        Class<?> current = type;
        while (current != null) {
            for (Field field : current.getDeclaredFields()) {
                if (field.getName().equals(name) && fieldType.isAssignableFrom(field.getType())) {
                    field.setAccessible(true);
                    return field;
                }
            }
            current = current.getSuperclass();
        }
        throw new IllegalStateException("Unable to find field " + name + " on " + type.getName());
    }

    private static Object field(Object target, String name) throws Exception {
        Class<?> current = target.getClass();
        while (current != null) {
            for (Field field : current.getDeclaredFields()) {
                if (field.getName().equals(name)) {
                    field.setAccessible(true);
                    return field.get(target);
                }
            }
            current = current.getSuperclass();
        }
        throw new IllegalStateException("Unable to find field " + name + " on " + target.getClass().getName());
    }

    private static double number(Object target, String methodName) throws Exception {
        Object value = invokeByName(target, methodName, null);
        return ((Number) value).doubleValue();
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
