package baritonemcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.ItemStack;

/** Reads the vanilla recipe files. The server still validates every craft. */
final class Recipes {
    /** One grid cell: item ids, or tags prefixed with '#'. */
    record Ingredient(List<String> options) {
        boolean matches(ItemStack stack) {
            if (stack.isEmpty()) {
                return false;
            }
            String id = itemId(stack);
            for (String option : options) {
                if (option.startsWith("#")) {
                    if (stack.is(TagKey.create(Registries.ITEM, Identifier.parse(option.substring(1))))) {
                        return true;
                    }
                } else if (option.equals(id)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public String toString() {
            return String.join(" or ", options);
        }
    }

    /** cells is row-major with null for empty cells. */
    record Crafting(String result, int count, int width, int height, List<Ingredient> cells) {
        boolean fits(int gridWidth, int gridHeight) {
            return width <= gridWidth && height <= gridHeight;
        }
    }

    record Smelting(String result, Ingredient input, int ticks) {
    }

    private static List<Crafting> crafting;
    private static List<Smelting> smelting;

    private Recipes() {
    }

    static String itemId(ItemStack stack) {
        return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }

    static String normalize(String id) {
        String trimmed = id == null ? "" : id.trim().toLowerCase(java.util.Locale.ROOT);
        return trimmed.isEmpty() || trimmed.contains(":") ? trimmed : "minecraft:" + trimmed;
    }

    static synchronized List<Crafting> craftingFor(String result) throws IOException {
        load();
        return crafting.stream().filter(recipe -> recipe.result().equals(result)).toList();
    }

    static synchronized Smelting smeltingFor(ItemStack input) throws IOException {
        load();
        return smelting.stream().filter(recipe -> recipe.input().matches(input)).findFirst().orElse(null);
    }

    private static void load() throws IOException {
        if (crafting != null) {
            return;
        }
        List<Crafting> crafts = new ArrayList<>();
        List<Smelting> smelts = new ArrayList<>();
        Path root = FabricLoader.getInstance().getModContainer("minecraft")
                .flatMap(mod -> mod.findPath("data/minecraft/recipe"))
                .orElseThrow(() -> new IOException("Minecraft recipe data not found"));
        List<Path> files;
        try (Stream<Path> stream = Files.walk(root)) {
            files = stream.filter(path -> path.toString().endsWith(".json")).sorted().toList();
        }
        for (Path file : files) {
            try {
                parse(Json.parseObject(Files.readString(file)), crafts, smelts);
            } catch (RuntimeException exception) {
                Log.warn("Skipping recipe " + file + ": " + exception.getMessage());
            }
        }
        smelting = smelts;
        crafting = crafts;
    }

    private static void parse(JsonObject json, List<Crafting> crafts, List<Smelting> smelts) {
        switch (Json.string(json, "type", "")) {
            case "minecraft:crafting_shaped" -> {
                JsonArray pattern = json.getAsJsonArray("pattern");
                JsonObject key = json.getAsJsonObject("key");
                int width = pattern.get(0).getAsString().length();
                List<Ingredient> cells = new ArrayList<>();
                for (JsonElement row : pattern) {
                    for (char symbol : row.getAsString().toCharArray()) {
                        cells.add(symbol == ' ' ? null : ingredient(key.get(String.valueOf(symbol))));
                    }
                }
                add(json, width, pattern.size(), cells, crafts);
            }
            case "minecraft:crafting_shapeless" -> {
                List<Ingredient> cells = new ArrayList<>();
                for (JsonElement element : json.getAsJsonArray("ingredients")) {
                    cells.add(ingredient(element));
                }
                int width = cells.size() <= 1 ? 1 : cells.size() <= 4 ? 2 : 3;
                while (cells.size() % width != 0) {
                    cells.add(null);
                }
                add(json, width, cells.size() / width, cells, crafts);
            }
            case "minecraft:smelting" -> smelts.add(new Smelting(
                    json.getAsJsonObject("result").get("id").getAsString(),
                    ingredient(json.get("ingredient")),
                    Json.integer(json, "cookingtime", 200)));
            default -> {
            }
        }
    }

    private static void add(JsonObject json, int width, int height, List<Ingredient> cells, List<Crafting> crafts) {
        JsonObject result = json.getAsJsonObject("result");
        crafts.add(new Crafting(result.get("id").getAsString(), Json.integer(result, "count", 1), width, height, cells));
    }

    private static Ingredient ingredient(JsonElement element) {
        List<String> options = new ArrayList<>();
        if (element.isJsonArray()) {
            element.getAsJsonArray().forEach(option -> options.add(option.getAsString()));
        } else {
            options.add(element.getAsString());
        }
        return new Ingredient(List.copyOf(options));
    }
}
