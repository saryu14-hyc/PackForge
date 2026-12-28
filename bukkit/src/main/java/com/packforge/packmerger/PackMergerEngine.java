package com.packforge.packmerger;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Merges ordered resource pack layers (directories and ZIPs), optimizes JSON & PNG assets,
 * injects atlas/modern item definitions, audits missing textures, and writes atomic output ZIP + SHA-1.
 */
public final class PackMergerEngine {

    private static final Comparator<String> PACK_PATH_ORDER =
            String.CASE_INSENSITIVE_ORDER.thenComparing(Comparator.naturalOrder());
    private static final Pattern LEGACY_ITEM_PATTERN = Pattern.compile("assets/minecraft/models/item/[^/]+\\.json");
    private static final Pattern MODEL_JSON_PATTERN = Pattern.compile("assets/[^/]+/models/.+\\.json");
    private static final Pattern TEXTURE_PNG_PATTERN = Pattern.compile("assets/[^/]+/textures/.+\\.png");
    private static final Set<String> VANILLA_ATLAS_DIRS = Set.of(
            "item", "items", "block", "blocks", "entity", "misc", "gui", "font"
    );
    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private record Layer(String name, Map<String, byte[]> files, JsonObject metadata) {}

    public MergeReport build(Path packsDir, MergeConfig config) throws IOException {
        long startNanos = System.nanoTime();
        Files.createDirectories(packsDir);

        List<String> warnings = new ArrayList<>();
        PackExclusions exclusions = PackExclusions.compile(config.excludeGlobs(), warnings::add);
        List<File> sources = resolveOrderedSources(packsDir, config, warnings);
        List<Layer> layers = new ArrayList<>(sources.size());

        for (File src : sources) {
            try {
                Layer layer = loadLayer(src, exclusions);
                if (!layer.files().isEmpty()) {
                    layers.add(layer);
                } else {
                    warnings.add("Layer '" + src.getName() + "' kosong / tidak berisi file pack.");
                }
            } catch (Exception ex) {
                warnings.add("Gagal membaca '" + src.getName() + "': " + ex.getMessage());
            }
        }

        TreeMap<String, byte[]> mergedEntries = new TreeMap<>(PACK_PATH_ORDER);
        Map<String, String> sourceOwner = new HashMap<>();
        List<String> cmdConflicts = new ArrayList<>();
        JsonObject mergedLanguageMeta = new JsonObject();
        JsonArray mergedFilterBlocks = new JsonArray();
        JsonObject mergedSodiumMeta = new JsonObject();
        JsonArray mergedOverlayEntries = new JsonArray();
        Set<JsonElement> seenOverlays = new HashSet<>();

        for (Layer layer : layers) {
            collectMetadata(layer.metadata(), mergedLanguageMeta, mergedFilterBlocks, mergedSodiumMeta, mergedOverlayEntries, seenOverlays);
            for (Map.Entry<String, byte[]> entry : layer.files().entrySet()) {
                String path = entry.getKey();
                if ("pack.mcmeta".equals(path)) continue;
                byte[] rawBytes = entry.getValue();
                byte[] existing = mergedEntries.get(path);
                if (existing == null) {
                    mergedEntries.put(path, rawBytes);
                    sourceOwner.put(path, layer.name());
                    continue;
                }

                String prevOwner = sourceOwner.getOrDefault(path, "lower");
                if (config.mergeAdditiveAssets() && !AdditiveJsonMerger.additiveType(path).isEmpty()) {
                    JsonObject low = AdditiveJsonMerger.parseObject(existing);
                    JsonObject high = AdditiveJsonMerger.parseObject(rawBytes);
                    if (low != null && high != null) {
                        JsonObject merged = AdditiveJsonMerger.mergeAdditive(path, low, high);
                        mergedEntries.put(path, merged.toString().getBytes(StandardCharsets.UTF_8));
                        sourceOwner.put(path, prevOwner + "+" + layer.name());
                        continue;
                    }
                }

                if (config.mergeItemModels() && AdditiveJsonMerger.isLegacyItemModel(path)) {
                    JsonObject low = AdditiveJsonMerger.parseObject(existing);
                    JsonObject high = AdditiveJsonMerger.parseObject(rawBytes);
                    if (low != null && high != null) {
                        JsonObject merged = AdditiveJsonMerger.mergeLegacyItemModel(
                                path, low, high, prevOwner, layer.name(), cmdConflicts
                        );
                        mergedEntries.put(path, merged.toString().getBytes(StandardCharsets.UTF_8));
                        sourceOwner.put(path, prevOwner + "+" + layer.name());
                        continue;
                    }
                }

                if (config.mergeItemModels() && AdditiveJsonMerger.isModernItemDefinition(path)) {
                    JsonObject low = AdditiveJsonMerger.parseObject(existing);
                    JsonObject high = AdditiveJsonMerger.parseObject(rawBytes);
                    if (low != null && high != null) {
                        JsonObject merged = AdditiveJsonMerger.mergeModernItemDefinition(
                                path, low, high, prevOwner, layer.name(), cmdConflicts
                        );
                        mergedEntries.put(path, merged.toString().getBytes(StandardCharsets.UTF_8));
                        sourceOwner.put(path, prevOwner + "+" + layer.name());
                        continue;
                    }
                }

                mergedEntries.put(path, rawBytes);
                sourceOwner.put(path, layer.name());
            }
        }

        mergedEntries.put("pack.mcmeta", buildPackMcmeta(
                config, mergedLanguageMeta, mergedFilterBlocks, mergedSodiumMeta, mergedOverlayEntries
        ));

        if (config.autoAtlasDirectories()) {
            ensureAtlasDirectories(mergedEntries);
        }

        if (config.generateModernItemDefinitions()) {
            List<String> legacyPaths = mergedEntries.keySet().stream()
                    .filter(p -> LEGACY_ITEM_PATTERN.matcher(p).matches())
                    .toList();
            for (String legacyPath : legacyPaths) {
                int slash = legacyPath.lastIndexOf('/');
                String fileName = legacyPath.substring(slash + 1);
                String itemName = fileName.substring(0, fileName.length() - ".json".length());
                String modernPath = "assets/minecraft/items/" + itemName + ".json";
                JsonObject legacyObj = AdditiveJsonMerger.parseObject(mergedEntries.get(legacyPath));
                if (legacyObj == null) continue;
                JsonObject generated = AdditiveJsonMerger.convertLegacyItemModelToModern(itemName, legacyObj);
                if (generated == null) continue;
                byte[] existingModern = mergedEntries.get(modernPath);
                if (existingModern == null) {
                    mergedEntries.put(modernPath, generated.toString().getBytes(StandardCharsets.UTF_8));
                    continue;
                }
                if (config.mergeItemModels()) {
                    JsonObject existingObj = AdditiveJsonMerger.parseObject(existingModern);
                    if (existingObj != null) {
                        JsonObject merged = AdditiveJsonMerger.mergeModernItemDefinition(
                                modernPath,
                                generated,
                                existingObj,
                                sourceOwner.getOrDefault(legacyPath, "legacy"),
                                sourceOwner.getOrDefault(modernPath, "modern"),
                                new ArrayList<>()
                        );
                        mergedEntries.put(modernPath, merged.toString().getBytes(StandardCharsets.UTF_8));
                    }
                }
            }
        }

        long rawBefore = 0L;
        for (byte[] bytes : mergedEntries.values()) rawBefore += bytes.length;

        List<String> resizedPngs = new ArrayList<>();
        TreeMap<String, byte[]> optimized = new TreeMap<>(PACK_PATH_ORDER);
        Set<String> allPaths = mergedEntries.keySet();

        for (Map.Entry<String, byte[]> entry : mergedEntries.entrySet()) {
            String path = entry.getKey();
            byte[] bytes = entry.getValue();
            String lower = path.toLowerCase();
            byte[] outBytes;
            if (lower.endsWith(".json")) {
                outBytes = AssetOptimizer.optimizeJson(bytes, config.minifyJson(), config.stripJsonComments());
            } else if (lower.endsWith(".png")) {
                boolean hasMcmeta = allPaths.contains(path + ".mcmeta");
                AssetOptimizer.PngResult res = AssetOptimizer.optimizePng(
                        path, bytes, hasMcmeta,
                        config.optimizePng(), config.maxTextureSize(),
                        config.maxAnimatedFrameWidth(), config.skipFontResize()
                );
                if (res.resizedNote() != null) resizedPngs.add(res.resizedNote());
                if (res.malformedReason() != null) warnings.add(res.malformedReason());
                outBytes = res.bytes();
            } else {
                outBytes = bytes;
            }
            optimized.put(path, outBytes);
        }

        List<String> missingTextures = config.auditMissingTextures()
                ? auditMissingTextures(optimized)
                : List.of();

        long rawAfter = 0L;
        for (byte[] bytes : optimized.values()) rawAfter += bytes.length;

        Path zipPath = config.outputZipPath().toAbsolutePath();
        int level = Math.max(0, Math.min(9, config.zipCompressionLevel()));
        writeZipAtomic(zipPath, optimized, level);

        long zipBytes = Files.size(zipPath);
        String sha1Hex = sha1(zipPath);
        String baseName = zipPath.getFileName().toString();
        String shaFileName = (baseName.endsWith(".zip") ? baseName.substring(0, baseName.length() - 4) : baseName) + ".sha1";

        if (config.writeSha1()) {
            Path shaFile = zipPath.resolveSibling(shaFileName);
            Files.writeString(shaFile, sha1Hex + "\n", StandardCharsets.UTF_8);
            makeWorldReadable(shaFile);
        }

        if (config.mirrorExportDir() != null) {
            Path mirrorDir = config.mirrorExportDir();
            Files.createDirectories(mirrorDir);
            copyAtomic(zipPath, mirrorDir.resolve(baseName));
            if (config.writeSha1()) {
                Path mirrorSha = mirrorDir.resolve(shaFileName);
                Files.writeString(mirrorSha, sha1Hex + "\n", StandardCharsets.UTF_8);
                makeWorldReadable(mirrorSha);
            }
        }

        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        return new MergeReport(
                layers.stream().map(Layer::name).toList(),
                optimized.size(),
                rawBefore,
                rawAfter,
                zipBytes,
                sha1Hex,
                resizedPngs,
                config.warnConflicts() ? cmdConflicts : List.of(),
                missingTextures,
                warnings,
                elapsedMs
        );
    }

    private List<File> resolveOrderedSources(Path packsDir, MergeConfig config, List<String> warnings) {
        Map<Path, File> unique = new LinkedHashMap<>();

        File[] packFiles = packsDir.toFile().listFiles(f ->
                f.isDirectory() || f.getName().toLowerCase().endsWith(".zip"));
        if (packFiles != null) {
            Arrays.sort(packFiles, Comparator.comparing(File::getName, String.CASE_INSENSITIVE_ORDER));
            for (File file : packFiles) {
                unique.put(file.toPath().toAbsolutePath().normalize(), file);
            }
        }

        for (Path extPath : config.externalSources()) {
            Path normalized = extPath.toAbsolutePath().normalize();
            File extFile = normalized.toFile();
            if (!extFile.exists()) {
                warnings.add("Sumber eksternal tidak ditemukan (dilewati): " + normalized);
                continue;
            }
            if (!extFile.isDirectory() && !extFile.getName().toLowerCase().endsWith(".zip")) {
                warnings.add("Sumber eksternal bukan folder atau .zip (dilewati): " + normalized);
                continue;
            }
            unique.putIfAbsent(normalized, extFile);
        }

        List<File> candidates = new ArrayList<>(unique.values());
        if (config.priorityOrder().isEmpty()) {
            return candidates;
        }

        List<File> ordered = new ArrayList<>();
        Set<Path> used = new HashSet<>();
        for (String item : config.priorityOrder()) {
            String normalizedItem = Path.of(item).normalize().toString();
            for (File file : candidates) {
                Path norm = file.toPath().toAbsolutePath().normalize();
                if (used.contains(norm)) continue;
                if (file.getName().equalsIgnoreCase(item) || norm.toString().equalsIgnoreCase(normalizedItem)) {
                    used.add(norm);
                    ordered.add(file);
                    break;
                }
            }
        }
        for (File file : candidates) {
            if (!used.contains(file.toPath().toAbsolutePath().normalize())) {
                ordered.add(file);
            }
        }
        return ordered;
    }

    private Layer loadLayer(File source, PackExclusions exclusions) throws IOException {
        TreeMap<String, byte[]> raw = new TreeMap<>(PACK_PATH_ORDER);
        if (source.isDirectory()) {
            Path base = source.toPath();
            try (Stream<Path> stream = Files.walk(base)) {
                stream.filter(Files::isRegularFile).sorted().forEach(file -> {
                    String rel = base.relativize(file).toString().replace('\\', '/');
                    if (PackExclusions.isSafePackPath(rel) && !exclusions.matches(rel)) {
                        try {
                            raw.put(rel, Files.readAllBytes(file));
                        } catch (IOException e) {
                            throw new IllegalStateException(e);
                        }
                    }
                });
            }
        } else {
            try (ZipInputStream zis = new ZipInputStream(new FileInputStream(source), StandardCharsets.UTF_8)) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    String rel = entry.getName().replace('\\', '/');
                    if (!entry.isDirectory() && PackExclusions.isSafePackPath(rel) && !exclusions.matches(rel)) {
                        byte[] bytes = zis.readAllBytes();
                        raw.merge(rel, bytes, (first, second) ->
                                Arrays.compareUnsigned(first, second) >= 0 ? first : second);
                    }
                    zis.closeEntry();
                }
            }
        }

        Map<String, byte[]> normalized = normalizeRootPrefix(raw);
        JsonObject meta = AdditiveJsonMerger.parseObject(normalized.get("pack.mcmeta"));
        if (meta == null) meta = new JsonObject();
        return new Layer(source.getName(), normalized, meta);
    }

    private Map<String, byte[]> normalizeRootPrefix(Map<String, byte[]> entries) {
        boolean hasRoot = entries.containsKey("pack.mcmeta")
                || entries.keySet().stream().anyMatch(k -> k.startsWith("assets/"));
        if (hasRoot) return entries;

        String marker = null;
        for (String key : entries.keySet()) {
            if (key.endsWith("/pack.mcmeta") || key.contains("/assets/")) {
                marker = key;
                break;
            }
        }
        if (marker == null) return entries;

        String prefix = marker.endsWith("/pack.mcmeta")
                ? marker.substring(0, marker.length() - "pack.mcmeta".length())
                : marker.substring(0, marker.indexOf("/assets/") + 1);

        Map<String, byte[]> unwrapped = new LinkedHashMap<>(entries.size());
        for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
            if (entry.getKey().startsWith(prefix)) {
                String stripped = entry.getKey().substring(prefix.length());
                if (!stripped.isEmpty()) unwrapped.put(stripped, entry.getValue());
            }
        }
        return unwrapped;
    }

    private void collectMetadata(
            JsonObject meta,
            JsonObject langOut,
            JsonArray filterBlocksOut,
            JsonObject sodiumOut,
            JsonArray overlaysOut,
            Set<JsonElement> seenOverlays
    ) {
        JsonObject lang = meta.getAsJsonObject("language");
        if (lang != null) lang.entrySet().forEach(e -> langOut.add(e.getKey(), e.getValue().deepCopy()));

        JsonObject filter = meta.getAsJsonObject("filter");
        if (filter != null && filter.getAsJsonArray("block") != null) {
            filter.getAsJsonArray("block").forEach(el -> filterBlocksOut.add(el.deepCopy()));
        }

        JsonObject sodium = meta.getAsJsonObject("sodium");
        if (sodium != null) sodium.entrySet().forEach(e -> sodiumOut.add(e.getKey(), e.getValue().deepCopy()));

        JsonObject overlays = meta.getAsJsonObject("overlays");
        if (overlays != null && overlays.getAsJsonArray("entries") != null) {
            for (JsonElement el : overlays.getAsJsonArray("entries")) {
                if (el.isJsonObject() && seenOverlays.add(el)) {
                    overlaysOut.add(el.deepCopy());
                }
            }
        }
    }

    private byte[] buildPackMcmeta(
            MergeConfig config,
            JsonObject languageMeta,
            JsonArray filterBlocks,
            JsonObject sodiumMeta,
            JsonArray overlayEntries
    ) {
        int minFmt = Math.max(1, config.supportedMinFormat());
        int maxFmt = Math.max(minFmt, config.supportedMaxFormat());

        JsonObject pack = new JsonObject();
        pack.addProperty("pack_format", config.packFormat());
        if (maxFmt >= 65) {
            pack.addProperty("min_format", minFmt);
            pack.addProperty("max_format", maxFmt);
        }
        if (minFmt < 65 && maxFmt >= 18 && minFmt < maxFmt) {
            JsonObject supported = new JsonObject();
            supported.addProperty("min_inclusive", minFmt);
            supported.addProperty("max_inclusive", maxFmt);
            pack.add("supported_formats", supported);
        }
        pack.addProperty("description", config.description());

        JsonObject root = new JsonObject();
        root.add("pack", pack);
        if (languageMeta.size() > 0) root.add("language", languageMeta);
        if (filterBlocks.size() > 0) {
            JsonObject filter = new JsonObject();
            filter.add("block", filterBlocks);
            root.add("filter", filter);
        }
        if (sodiumMeta.size() > 0) root.add("sodium", sodiumMeta);
        if (overlayEntries.size() > 0) {
            JsonObject overlays = new JsonObject();
            overlays.add("entries", overlayEntries);
            root.add("overlays", overlays);
        }
        return PRETTY_GSON.toJson(root).getBytes(StandardCharsets.UTF_8);
    }

    private void ensureAtlasDirectories(Map<String, byte[]> entries) {
        Set<String> customPrefixes = new LinkedHashSet<>();
        for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
            if (!MODEL_JSON_PATTERN.matcher(entry.getKey()).matches()) continue;
            JsonObject obj = AdditiveJsonMerger.parseObject(entry.getValue());
            if (obj == null) continue;
            JsonObject textures = obj.getAsJsonObject("textures");
            if (textures == null) continue;
            for (Map.Entry<String, JsonElement> texEntry : textures.entrySet()) {
                JsonElement val = texEntry.getValue();
                if (!val.isJsonPrimitive() || !val.getAsJsonPrimitive().isString()) continue;
                String ref = val.getAsString();
                if (ref.startsWith("#")) continue;
                int colon = ref.indexOf(':');
                String tex = colon >= 0 ? ref.substring(colon + 1) : ref;
                int slash = tex.indexOf('/');
                if (slash <= 0) continue;
                String firstDir = tex.substring(0, slash);
                if (!VANILLA_ATLAS_DIRS.contains(firstDir)) {
                    customPrefixes.add(firstDir);
                }
            }
        }
        if (customPrefixes.isEmpty()) return;

        String atlasPath = "assets/minecraft/atlases/blocks.json";
        JsonObject atlas = AdditiveJsonMerger.parseObject(entries.get(atlasPath));
        if (atlas == null) atlas = new JsonObject();
        JsonArray sources = atlas.get("sources") instanceof JsonArray arr ? arr.deepCopy() : new JsonArray();
        Set<String> covered = new HashSet<>();
        for (JsonElement el : sources) {
            if (!(el instanceof JsonObject obj)) continue;
            if ("directory".equals(asStringOrNull(obj.get("type")))) {
                String src = asStringOrNull(obj.get("source"));
                if (src != null) covered.add(trimSlashes(src));
            }
        }
        boolean changed = false;
        for (String dir : customPrefixes) {
            if (!covered.contains(dir)) {
                JsonObject dirSource = new JsonObject();
                dirSource.addProperty("type", "directory");
                dirSource.addProperty("source", dir);
                dirSource.addProperty("prefix", dir + "/");
                sources.add(dirSource);
                changed = true;
            }
        }
        if (changed) {
            atlas.add("sources", sources);
            entries.put(atlasPath, atlas.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String asStringOrNull(JsonElement el) {
        return (el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) ? el.getAsString() : null;
    }

    private static String trimSlashes(String raw) {
        int start = 0;
        int end = raw.length();
        while (start < end && raw.charAt(start) == '/') start++;
        while (end > start && raw.charAt(end - 1) == '/') end--;
        return raw.substring(start, end);
    }

    private List<String> auditMissingTextures(Map<String, byte[]> entries) {
        Set<String> available = new HashSet<>();
        for (String path : entries.keySet()) {
            if (TEXTURE_PNG_PATTERN.matcher(path).matches()) {
                available.add(path);
            }
        }
        List<String> missing = new ArrayList<>();
        for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
            if (!MODEL_JSON_PATTERN.matcher(entry.getKey()).matches()) continue;
            JsonObject obj = AdditiveJsonMerger.parseObject(entry.getValue());
            if (obj == null) continue;
            JsonObject textures = obj.getAsJsonObject("textures");
            if (textures == null) continue;
            for (Map.Entry<String, JsonElement> texEntry : textures.entrySet()) {
                JsonElement val = texEntry.getValue();
                if (!val.isJsonPrimitive() || !val.getAsJsonPrimitive().isString()) continue;
                String ref = val.getAsString();
                if (ref.startsWith("#")) continue;
                int colon = ref.indexOf(':');
                String ns = colon < 0 ? "minecraft" : ref.substring(0, colon);
                String tex = colon < 0 ? ref : ref.substring(colon + 1);
                if (tex.endsWith(".png")) tex = tex.substring(0, tex.length() - 4);
                String texPath = "assets/" + ns + "/textures/" + tex + ".png";
                if (available.contains(texPath)) continue;
                if ("minecraft".equals(ns) && isVanillaBuiltinDir(tex)) continue;
                missing.add(entry.getKey() + " [" + texEntry.getKey() + " -> " + ref + "]");
            }
        }
        return missing;
    }

    private static boolean isVanillaBuiltinDir(String tex) {
        return tex.startsWith("item/") || tex.startsWith("items/")
                || tex.startsWith("block/") || tex.startsWith("blocks/")
                || tex.startsWith("entity/") || tex.startsWith("misc/") || tex.startsWith("gui/");
    }

    private void writeZipAtomic(Path target, Map<String, byte[]> entries, int compressionLevel) throws IOException {
        Files.createDirectories(target.getParent());
        Path temp = Files.createTempFile(target.getParent(), ".packforge-pack-", ".zip");
        try {
            try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(temp), StandardCharsets.UTF_8)) {
                zos.setLevel(compressionLevel);
                FileTime zeroTime = FileTime.fromMillis(0L);
                for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                    ZipEntry zipEntry = new ZipEntry(entry.getKey());
                    zipEntry.setLastModifiedTime(zeroTime);
                    zos.putNextEntry(zipEntry);
                    new ByteArrayInputStream(entry.getValue()).transferTo(zos);
                    zos.closeEntry();
                }
            }
            moveAtomic(temp, target);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private void copyAtomic(Path source, Path target) throws IOException {
        Path temp = Files.createTempFile(target.getParent(), ".packforge-mirror-", ".zip");
        try {
            Files.copy(source, temp, StandardCopyOption.REPLACE_EXISTING);
            moveAtomic(temp, target);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private void moveAtomic(Path source, Path target) throws IOException {
        makeWorldReadable(source);
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
        makeWorldReadable(target);
    }

    private void makeWorldReadable(Path path) {
        try {
            Set<PosixFilePermission> perms = new HashSet<>(Files.getPosixFilePermissions(path));
            perms.add(PosixFilePermission.OWNER_READ);
            perms.add(PosixFilePermission.OWNER_WRITE);
            perms.add(PosixFilePermission.GROUP_READ);
            perms.add(PosixFilePermission.OTHERS_READ);
            Files.setPosixFilePermissions(path, perms);
        } catch (Exception ignored) {
            // Non-POSIX filesystems skip POSIX perms.
        }
    }

    private String sha1(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            try (var input = Files.newInputStream(path)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = input.read(buf)) > 0) {
                    digest.update(buf, 0, n);
                }
            }
            byte[] hash = digest.digest();
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IOException("SHA-1 computation failed", e);
        }
    }
}
