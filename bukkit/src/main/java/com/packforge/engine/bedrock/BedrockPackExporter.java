package com.packforge.engine.bedrock;

import com.packforge.engine.config.PackForgeConfig;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Generates Geyser v2 {@code custom_mappings/packforge_items.json} and {@code PackForge-Bedrock-Custom.mcpack}
 * from legacy 1.20.x Java resource packs so Paper 1.20.4+ servers can export Bedrock custom items without
 * CraftEngine's 1.21.4+ restriction.
 */
public final class BedrockPackExporter {

    private static final Pattern LEGACY_ITEM_MODEL = Pattern.compile("assets/minecraft/models/item/([^/]+)\\.json");
    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public record ExportResult(
            int mappedItems,
            int copiedTextures,
            Path mappingsJsonPath,
            Path mcpackPath
    ) {}

    public ExportResult export(
            Path javaSource,
            Path outputDir,
            String packName,
            String packDescription,
            Path geyserMappingsMirror,
            Path geyserPacksMirror
    ) throws IOException {
        Map<String, byte[]> files = loadPackFiles(javaSource);
        Map<String, String> itemTextureEntries = new TreeMap<>();
        TreeMap<String, byte[]> mcpackFiles = new TreeMap<>();
        JsonObject geyserItems = new JsonObject();
        int totalMappings = 0;

        for (Map.Entry<String, byte[]> entry : files.entrySet()) {
            Matcher matcher = LEGACY_ITEM_MODEL.matcher(entry.getKey());
            if (!matcher.matches()) continue;
            String baseMaterial = matcher.group(1);
            JsonObject itemJson = parseJson(entry.getValue());
            if (itemJson == null) continue;
            JsonArray overrides = itemJson.getAsJsonArray("overrides");
            if (overrides == null || overrides.isEmpty()) continue;

            JsonArray materialMappings = new JsonArray();
            for (JsonElement el : overrides) {
                if (!(el instanceof JsonObject overrideObj)) continue;
                JsonObject predicate = overrideObj.getAsJsonObject("predicate");
                if (predicate == null) continue;
                if (!(predicate.get("custom_model_data") instanceof JsonPrimitive cmdPrim) || !cmdPrim.isNumber()) {
                    continue;
                }
                int cmd = cmdPrim.getAsInt();
                if (!(overrideObj.get("model") instanceof JsonPrimitive modelPrim) || !modelPrim.isString()) {
                    continue;
                }

                String modelRef = modelPrim.getAsString();
                String resolvedTextureRef = resolveTextureReference(modelRef, files);
                String safeKey = sanitizeKey(baseMaterial + "_cmd_" + cmd);

                JsonArray predicates = new JsonArray();
                JsonObject cmdPred = new JsonObject();
                cmdPred.addProperty("type", "range_dispatch");
                cmdPred.addProperty("property", "custom_model_data");
                cmdPred.addProperty("index", 0);
                cmdPred.addProperty("threshold", cmd);
                predicates.add(cmdPred);

                JsonObject bedrockOptions = new JsonObject();
                bedrockOptions.addProperty("allow_offhand", true);

                if (resolvedTextureRef != null) {
                    String sourceTexPath = toTextureZipPath(resolvedTextureRef);
                    byte[] texBytes = files.get(sourceTexPath);
                    if (texBytes != null) {
                        String bedrockTexPath = "textures/packforge/" + safeKey;
                        mcpackFiles.put(bedrockTexPath + ".png", texBytes);
                        itemTextureEntries.put(safeKey, bedrockTexPath);
                        bedrockOptions.addProperty("icon", safeKey);
                    }
                }

                JsonObject mapping = new JsonObject();
                mapping.addProperty("bedrock_identifier", "geyser_custom:" + safeKey);
                mapping.addProperty("model", "minecraft:" + baseMaterial);
                mapping.add("predicate", predicates);
                mapping.add("bedrock_options", bedrockOptions);

                materialMappings.add(mapping);
                totalMappings++;
            }

            if (!materialMappings.isEmpty()) {
                geyserItems.add("minecraft:" + baseMaterial, materialMappings);
            }
        }

        JsonObject geyserRoot = new JsonObject();
        geyserRoot.addProperty("format_version", 2);
        geyserRoot.add("items", geyserItems);

        Files.createDirectories(outputDir);
        Path customMappingsDir = outputDir.resolve("custom_mappings");
        Files.createDirectories(customMappingsDir);
        Path mappingsPath = customMappingsDir.resolve("packforge_items.json");
        byte[] mappingsBytes = PRETTY_GSON.toJson(geyserRoot).getBytes(StandardCharsets.UTF_8);
        Files.write(mappingsPath, mappingsBytes);

        mcpackFiles.put("manifest.json", buildManifest(packName, packDescription));
        mcpackFiles.put("textures/item_texture.json", buildItemTextureJson(itemTextureEntries));
        Path mcpackPath = outputDir.resolve("PackForge-Bedrock-Custom.mcpack");
        writeZip(mcpackPath, mcpackFiles);

        if (geyserMappingsMirror != null) {
            Files.createDirectories(geyserMappingsMirror);
            Files.write(geyserMappingsMirror.resolve("packforge_items.json"), mappingsBytes);
        }
        if (geyserPacksMirror != null) {
            Files.createDirectories(geyserPacksMirror);
            Files.copy(mcpackPath, geyserPacksMirror.resolve("PackForge-Bedrock-Custom.mcpack"),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }

        return new ExportResult(totalMappings, itemTextureEntries.size(), mappingsPath, mcpackPath);
    }

    private static Map<String, byte[]> loadPackFiles(Path source) throws IOException {
        Map<String, byte[]> map = new LinkedHashMap<>();
        if (Files.isDirectory(source)) {
            try (Stream<Path> stream = Files.walk(source)) {
                stream.filter(Files::isRegularFile).sorted().forEach(file -> {
                    String rel = source.relativize(file).toString().replace('\\', '/');
                    try {
                        map.put(rel, Files.readAllBytes(file));
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                });
            }
            return map;
        }
        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(source), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (!entry.isDirectory()) {
                    map.put(entry.getName().replace('\\', '/'), zis.readAllBytes());
                }
                zis.closeEntry();
            }
        }
        return map;
    }

    private static String resolveTextureReference(String modelRef, Map<String, byte[]> files) {
        String modelPath = toModelZipPath(modelRef);
        JsonObject modelJson = parseJson(files.get(modelPath));
        if (modelJson == null) return null;
        JsonObject textures = modelJson.getAsJsonObject("textures");
        if (textures == null) return null;

        for (String preferred : new String[]{"layer0", "0", "all", "texture", "particle"}) {
            JsonElement val = textures.get(preferred);
            if (val != null && val.isJsonPrimitive() && !val.getAsString().startsWith("#")) {
                return val.getAsString();
            }
        }
        for (Map.Entry<String, JsonElement> entry : textures.entrySet()) {
            JsonElement val = entry.getValue();
            if (val != null && val.isJsonPrimitive() && !val.getAsString().startsWith("#")) {
                return val.getAsString();
            }
        }
        return null;
    }

    private static String toModelZipPath(String ref) {
        int colon = ref.indexOf(':');
        String ns = colon >= 0 ? ref.substring(0, colon) : "minecraft";
        String path = colon >= 0 ? ref.substring(colon + 1) : ref;
        if (path.endsWith(".json")) path = path.substring(0, path.length() - 5);
        return "assets/" + ns + "/models/" + path + ".json";
    }

    private static String toTextureZipPath(String ref) {
        int colon = ref.indexOf(':');
        String ns = colon >= 0 ? ref.substring(0, colon) : "minecraft";
        String path = colon >= 0 ? ref.substring(colon + 1) : ref;
        if (path.endsWith(".png")) path = path.substring(0, path.length() - 4);
        return "assets/" + ns + "/textures/" + path + ".png";
    }

    private static byte[] buildManifest(String name, String description) {
        JsonObject header = new JsonObject();
        header.addProperty("name", name);
        header.addProperty("description", description);
        header.addProperty("uuid", PackForgeConfig.deterministicUuid("header:" + name).toString());
        header.add("version", versionArray(1, 0, 0));
        header.add("min_engine_version", versionArray(1, 20, 40));

        JsonObject module = new JsonObject();
        module.addProperty("type", "resources");
        module.addProperty("uuid", PackForgeConfig.deterministicUuid("resources:" + name).toString());
        module.add("version", versionArray(1, 0, 0));

        JsonArray modules = new JsonArray();
        modules.add(module);

        JsonObject root = new JsonObject();
        root.addProperty("format_version", 2);
        root.add("header", header);
        root.add("modules", modules);
        return PRETTY_GSON.toJson(root).getBytes(StandardCharsets.UTF_8);
    }

    private static JsonArray versionArray(int major, int minor, int patch) {
        JsonArray arr = new JsonArray();
        arr.add(major);
        arr.add(minor);
        arr.add(patch);
        return arr;
    }

    private static byte[] buildItemTextureJson(Map<String, String> entries) {
        JsonObject textureData = new JsonObject();
        entries.entrySet().stream()
                .sorted(Map.Entry.comparingByKey(Comparator.naturalOrder()))
                .forEach(entry -> {
                    JsonObject obj = new JsonObject();
                    obj.addProperty("textures", entry.getValue());
                    textureData.add(entry.getKey(), obj);
                });

        JsonObject root = new JsonObject();
        root.addProperty("resource_pack_name", "packforge_custom");
        root.addProperty("texture_name", "atlas.items");
        root.add("texture_data", textureData);
        return PRETTY_GSON.toJson(root).getBytes(StandardCharsets.UTF_8);
    }

    private static JsonObject parseJson(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return null;
        try {
            JsonElement el = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
            return el.isJsonObject() ? el.getAsJsonObject() : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String sanitizeKey(String raw) {
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = Character.toLowerCase(raw.charAt(i));
            out.append((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' ? c : '_');
        }
        return out.toString();
    }

    private static void writeZip(Path target, Map<String, byte[]> files) throws IOException {
        Files.createDirectories(target.getParent());
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(target), StandardCharsets.UTF_8)) {
            for (Map.Entry<String, byte[]> entry : files.entrySet()) {
                zos.putNextEntry(new ZipEntry(entry.getKey()));
                new ByteArrayInputStream(entry.getValue()).transferTo(zos);
                zos.closeEntry();
            }
        }
    }
}
