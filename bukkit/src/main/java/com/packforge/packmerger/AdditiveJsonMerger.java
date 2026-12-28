package com.packforge.packmerger;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Performs additive JSON merging for lang, fonts, atlases, sounds, equipment, legacy overrides, and 1.21.4+ item models.
 */
public final class AdditiveJsonMerger {

    private static final Pattern ADDITIVE_PATTERN = Pattern.compile("assets/[^/]+/(?:(lang|font|atlases|equipment)/.+|sounds)\\.json");
    private static final Pattern LEGACY_ITEM_MODEL = Pattern.compile("assets/[^/]+/models/item/[^/]+\\.json");
    private static final Pattern MODERN_ITEM_DEF = Pattern.compile("assets/[^/]+/items/[^/]+\\.json");

    private AdditiveJsonMerger() {}

    public static String additiveType(String path) {
        Matcher m = ADDITIVE_PATTERN.matcher(path);
        if (!m.matches()) return "";
        String group = m.group(1);
        return (group == null || group.isEmpty()) ? "sounds" : group;
    }

    public static boolean isLegacyItemModel(String path) {
        return LEGACY_ITEM_MODEL.matcher(path).matches();
    }

    public static boolean isModernItemDefinition(String path) {
        return MODERN_ITEM_DEF.matcher(path).matches();
    }

    public static JsonObject parseObject(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return null;
        try {
            JsonElement parsed = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
            return parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    public static JsonObject mergeAdditive(String path, JsonObject lower, JsonObject higher) {
        return switch (additiveType(path)) {
            case "lang" -> mergeLang(lower, higher);
            case "font" -> mergeDistinctArray(lower, higher, "providers", true);
            case "atlases" -> mergeDistinctArray(lower, higher, "sources", false);
            case "sounds" -> mergeSounds(lower, higher);
            case "equipment" -> mergeEquipment(lower, higher);
            default -> higher.deepCopy();
        };
    }

    private static JsonObject mergeLang(JsonObject lower, JsonObject higher) {
        JsonObject result = lower.deepCopy();
        for (Map.Entry<String, JsonElement> entry : higher.entrySet()) {
            if (entry.getValue().isJsonPrimitive()) {
                result.add(entry.getKey(), entry.getValue().deepCopy());
            }
        }
        return result;
    }

    private static JsonObject mergeDistinctArray(JsonObject lower, JsonObject higher, String key, boolean highFirst) {
        JsonObject result = new JsonObject();
        for (JsonObject src : List.of(lower, higher)) {
            for (Map.Entry<String, JsonElement> entry : src.entrySet()) {
                if (!key.equals(entry.getKey())) {
                    result.add(entry.getKey(), entry.getValue().deepCopy());
                }
            }
        }

        JsonArray lowArr = lower.get(key) instanceof JsonArray a ? a : new JsonArray();
        JsonArray highArr = higher.get(key) instanceof JsonArray a ? a : new JsonArray();
        Set<JsonElement> seen = new HashSet<>();
        List<JsonElement> ordered = new ArrayList<>();

        for (JsonArray src : List.of(highArr, lowArr)) {
            List<JsonElement> items = new ArrayList<>(src.size());
            src.forEach(items::add);
            if (!highFirst) {
                Collections.reverse(items);
            }
            for (JsonElement el : items) {
                if (seen.add(el)) {
                    ordered.add(el);
                }
            }
        }
        if (!highFirst) {
            Collections.reverse(ordered);
        }
        JsonArray merged = new JsonArray();
        for (JsonElement el : ordered) {
            merged.add(el.deepCopy());
        }
        result.add(key, merged);
        return result;
    }

    private static JsonObject mergeSounds(JsonObject lower, JsonObject higher) {
        JsonObject result = lower.deepCopy();
        for (Map.Entry<String, JsonElement> entry : higher.entrySet()) {
            if (!entry.getValue().isJsonObject()) continue;
            String eventName = entry.getKey();
            JsonObject higherEvent = entry.getValue().getAsJsonObject();
            JsonElement previous = result.get(eventName);
            boolean higherReplaces = isBooleanTrue(higherEvent.get("replace"));

            if (previous != null && previous.isJsonObject() && !higherReplaces) {
                JsonObject merged = previous.getAsJsonObject().deepCopy();
                boolean lowerReplaces = isBooleanTrue(merged.get("replace"));
                for (Map.Entry<String, JsonElement> field : higherEvent.entrySet()) {
                    if ("sounds".equals(field.getKey())) continue;
                    if ("replace".equals(field.getKey()) && lowerReplaces
                            && field.getValue().isJsonPrimitive() && !field.getValue().getAsBoolean()) {
                        continue;
                    }
                    merged.add(field.getKey(), field.getValue().deepCopy());
                }
                JsonArray sounds = new JsonArray();
                JsonArray prevSounds = merged.getAsJsonArray("sounds");
                if (prevSounds != null) prevSounds.forEach(sounds::add);
                JsonArray highSounds = higherEvent.getAsJsonArray("sounds");
                if (highSounds != null) {
                    for (JsonElement s : highSounds) sounds.add(s.deepCopy());
                }
                merged.add("sounds", sounds);
                result.add(eventName, merged);
            } else {
                result.add(eventName, higherEvent.deepCopy());
            }
        }
        return result;
    }

    private static boolean isBooleanTrue(JsonElement el) {
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isBoolean() && el.getAsBoolean();
    }

    private static JsonObject mergeEquipment(JsonObject lower, JsonObject higher) {
        if (!(lower.get("layers") instanceof JsonObject lowerLayers)) return higher.deepCopy();
        if (!(higher.get("layers") instanceof JsonObject higherLayers)) return lower.deepCopy();

        JsonObject result = lower.deepCopy();
        for (Map.Entry<String, JsonElement> entry : higher.entrySet()) {
            if (!"layers".equals(entry.getKey())) {
                result.add(entry.getKey(), entry.getValue().deepCopy());
            }
        }
        JsonObject outLayers = result.getAsJsonObject("layers");
        if (outLayers == null) {
            outLayers = new JsonObject();
            result.add("layers", outLayers);
        }
        for (Map.Entry<String, JsonElement> slotEntry : higherLayers.entrySet()) {
            if (!(slotEntry.getValue() instanceof JsonArray arr)) continue;
            if (outLayers.get(slotEntry.getKey()) instanceof JsonArray existing) {
                for (JsonElement el : arr) existing.add(el.deepCopy());
            } else {
                outLayers.add(slotEntry.getKey(), arr.deepCopy());
            }
        }
        if (outLayers.size() == 0 && lowerLayers.size() > 0) {
            result.add("layers", lowerLayers.deepCopy());
        }
        return result;
    }

    public static JsonObject mergeLegacyItemModel(
            String path,
            JsonObject lower,
            JsonObject higher,
            String lowerSource,
            String higherSource,
            List<String> conflictsOut
    ) {
        JsonObject result = lower.deepCopy();
        for (Map.Entry<String, JsonElement> entry : higher.entrySet()) {
            String key = entry.getKey();
            if (!"overrides".equals(key) && !"textures".equals(key)) {
                result.add(key, entry.getValue().deepCopy());
            }
        }
        if (lower.has("textures") || higher.has("textures")) {
            JsonObject mergedTex = new JsonObject();
            JsonObject lowTex = lower.getAsJsonObject("textures");
            if (lowTex != null) lowTex.entrySet().forEach(e -> mergedTex.add(e.getKey(), e.getValue().deepCopy()));
            JsonObject highTex = higher.getAsJsonObject("textures");
            if (highTex != null) highTex.entrySet().forEach(e -> mergedTex.add(e.getKey(), e.getValue().deepCopy()));
            result.add("textures", mergedTex);
        }

        List<JsonObject> overrides = new ArrayList<>();
        Map<JsonObject, String> sourceTrack = new IdentityHashMap<>();
        collectOverrides(path, lower, lowerSource, overrides, sourceTrack, conflictsOut, lowerSource);
        collectOverrides(path, higher, higherSource, overrides, sourceTrack, conflictsOut, lowerSource);

        boolean allPureCmd = !overrides.isEmpty() && overrides.stream().allMatch(AdditiveJsonMerger::isPureCustomModelData);
        if (allPureCmd) {
            overrides.sort(Comparator.comparing(AdditiveJsonMerger::cmdValue));
        }
        if (!overrides.isEmpty()) {
            JsonArray outArr = new JsonArray();
            overrides.forEach(outArr::add);
            result.add("overrides", outArr);
        }
        return result;
    }

    private static void collectOverrides(
            String path,
            JsonObject sourceObj,
            String layerName,
            List<JsonObject> overrides,
            Map<JsonObject, String> sourceTrack,
            List<String> conflictsOut,
            String fallbackSource
    ) {
        JsonArray arr = sourceObj.getAsJsonArray("overrides");
        if (arr == null) return;
        for (JsonElement el : arr) {
            if (!el.isJsonObject()) continue;
            JsonObject obj = el.getAsJsonObject();
            JsonElement rawPred = obj.get("predicate");
            if (rawPred == null || !rawPred.isJsonObject()) continue;
            JsonObject predicate = rawPred.getAsJsonObject();

            int existingIdx = -1;
            for (int i = 0; i < overrides.size(); i++) {
                if (predicate.equals(overrides.get(i).getAsJsonObject("predicate"))) {
                    existingIdx = i;
                    break;
                }
            }
            if (existingIdx >= 0) {
                JsonObject previous = overrides.remove(existingIdx);
                String prevSource = sourceTrack.getOrDefault(previous, fallbackSource);
                JsonElement prevModel = previous.get("model");
                JsonElement newModel = obj.get("model");
                if (prevModel != null ? !prevModel.equals(newModel) : newModel != null) {
                    conflictsOut.add(path + " predicate=" + predicate + " (" + prevSource + "=" + prevModel + " ditimpa " + layerName + "=" + newModel + ")");
                }
            }
            JsonObject copy = obj.deepCopy();
            overrides.add(copy);
            sourceTrack.put(copy, layerName);
        }
    }

    public static JsonObject mergeModernItemDefinition(
            String path,
            JsonObject lower,
            JsonObject higher,
            String lowerSource,
            String higherSource,
            List<String> conflictsOut
    ) {
        JsonObject result = lower.deepCopy();
        for (Map.Entry<String, JsonElement> entry : higher.entrySet()) {
            result.add(entry.getKey(), entry.getValue().deepCopy());
        }
        if (lower.get("model") instanceof JsonObject lowModel && higher.get("model") instanceof JsonObject highModel) {
            result.add("model", mergeModernModelNode(path, lowModel, highModel, lowerSource, higherSource, conflictsOut));
        }
        return result;
    }

    private static JsonObject mergeModernModelNode(
            String path,
            JsonObject lower,
            JsonObject higher,
            String lowerSource,
            String higherSource,
            List<String> conflictsOut
    ) {
        if (!isCmdSelector(lower) || !isCmdSelector(higher)) {
            return higher.deepCopy();
        }
        String lowType = normalizedType(lower);
        String highType = normalizedType(higher);
        if (!lowType.equals(highType)) {
            return higher.deepCopy();
        }

        JsonObject result = higher.deepCopy();
        if ("range_dispatch".equals(highType)) {
            Map<BigDecimal, JsonObject> byThreshold = new LinkedHashMap<>();
            addThresholds(lower.getAsJsonArray("entries"), byThreshold, null, path, lowerSource, higherSource);
            addThresholds(higher.getAsJsonArray("entries"), byThreshold, conflictsOut, path, lowerSource, higherSource);
            JsonArray sorted = new JsonArray();
            byThreshold.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(e -> sorted.add(e.getValue()));
            result.add("entries", sorted);
        } else if ("select".equals(highType)) {
            Map<JsonElement, JsonObject> byWhen = new LinkedHashMap<>();
            addSelectCases(lower.getAsJsonArray("cases"), byWhen, null, path, lowerSource, higherSource);
            addSelectCases(higher.getAsJsonArray("cases"), byWhen, conflictsOut, path, lowerSource, higherSource);
            JsonArray mergedCases = new JsonArray();
            byWhen.values().forEach(mergedCases::add);
            result.add("cases", mergedCases);
        }
        return result;
    }

    private static void addThresholds(
            JsonArray entries,
            Map<BigDecimal, JsonObject> byThreshold,
            List<String> conflictsOut,
            String path,
            String lowerSource,
            String higherSource
    ) {
        if (entries == null) return;
        for (JsonElement el : entries) {
            if (!(el instanceof JsonObject obj)) continue;
            if (!(obj.get("threshold") instanceof JsonPrimitive prim) || !prim.isNumber()) continue;
            BigDecimal t = prim.getAsBigDecimal().stripTrailingZeros();
            if (conflictsOut != null && byThreshold.containsKey(t) && !obj.equals(byThreshold.get(t))) {
                conflictsOut.add(path + " range_dispatch threshold=" + t + " (" + lowerSource + " ditimpa " + higherSource + ")");
            }
            byThreshold.put(t, obj.deepCopy());
        }
    }

    private static void addSelectCases(
            JsonArray cases,
            Map<JsonElement, JsonObject> byWhen,
            List<String> conflictsOut,
            String path,
            String lowerSource,
            String higherSource
    ) {
        if (cases == null) return;
        for (JsonElement el : cases) {
            if (!(el instanceof JsonObject obj)) continue;
            JsonElement when = obj.get("when");
            if (when == null) continue;
            if (conflictsOut != null && byWhen.containsKey(when) && !obj.equals(byWhen.get(when))) {
                conflictsOut.add(path + " select when=" + when + " (" + lowerSource + " ditimpa " + higherSource + ")");
            }
            byWhen.put(when, obj.deepCopy());
        }
    }

    private static boolean isCmdSelector(JsonObject obj) {
        String type = normalizedType(obj);
        JsonElement propEl = obj.get("property");
        String prop = (propEl != null && propEl.isJsonPrimitive()) ? stripMcPrefix(propEl.getAsString()) : "";
        return ("select".equals(type) || "range_dispatch".equals(type)) && "custom_model_data".equals(prop);
    }

    private static String normalizedType(JsonObject obj) {
        JsonElement typeEl = obj.get("type");
        return (typeEl != null && typeEl.isJsonPrimitive()) ? stripMcPrefix(typeEl.getAsString()) : "";
    }

    private static String stripMcPrefix(String s) {
        return s.startsWith("minecraft:") ? s.substring("minecraft:".length()) : s;
    }

    private static boolean isPureCustomModelData(JsonObject overrideObj) {
        JsonObject pred = overrideObj.getAsJsonObject("predicate");
        return pred != null && pred.size() == 1
                && pred.get("custom_model_data") instanceof JsonPrimitive prim && prim.isNumber();
    }

    private static BigDecimal cmdValue(JsonObject overrideObj) {
        return overrideObj.getAsJsonObject("predicate").get("custom_model_data").getAsBigDecimal().stripTrailingZeros();
    }

    /**
     * Generates Minecraft 1.21.4+ {@code assets/minecraft/items/<item>.json} from legacy 1.20.x override models.
     */
    public static JsonObject convertLegacyItemModelToModern(String itemName, JsonObject legacyObj) {
        JsonArray overrides = legacyObj.getAsJsonArray("overrides");
        if (overrides == null) return null;

        Map<BigDecimal, String> entriesByThreshold = new LinkedHashMap<>();
        for (JsonElement el : overrides) {
            if (!(el instanceof JsonObject obj)) continue;
            JsonObject pred = obj.getAsJsonObject("predicate");
            if (pred == null) continue;
            if (!(pred.get("custom_model_data") instanceof JsonPrimitive cmdPrim) || !cmdPrim.isNumber()) continue;
            if (!(obj.get("model") instanceof JsonPrimitive modelPrim) || !modelPrim.isString()) continue;
            entriesByThreshold.put(cmdPrim.getAsBigDecimal().stripTrailingZeros(), normalizeModelRef(modelPrim.getAsString()));
        }
        if (entriesByThreshold.isEmpty()) return null;

        JsonArray entriesArr = new JsonArray();
        entriesByThreshold.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> {
                    JsonObject entryObj = new JsonObject();
                    entryObj.add("threshold", new JsonPrimitive(entry.getKey()));
                    entryObj.add("model", simpleModel("minecraft:model", entry.getValue()));
                    entriesArr.add(entryObj);
                });

        JsonObject dispatch = new JsonObject();
        dispatch.addProperty("type", "minecraft:range_dispatch");
        dispatch.addProperty("property", "minecraft:custom_model_data");
        dispatch.addProperty("index", 0);
        dispatch.add("entries", entriesArr);
        dispatch.add("fallback", vanillaFallbackModel(itemName));

        JsonObject root = new JsonObject();
        root.add("model", dispatch);
        return root;
    }

    private static String normalizeModelRef(String raw) {
        return raw.indexOf(':') >= 0 ? raw : "minecraft:" + raw;
    }

    private static JsonObject simpleModel(String type, String model) {
        JsonObject obj = new JsonObject();
        obj.addProperty("type", type);
        obj.addProperty("model", model);
        return obj;
    }

    private static JsonObject vanillaFallbackModel(String itemName) {
        if (!"crossbow".equals(itemName)) {
            return simpleModel("minecraft:model", "minecraft:item/" + itemName);
        }
        JsonArray pullEntries = new JsonArray();
        JsonObject pull1 = new JsonObject();
        pull1.addProperty("threshold", 0.58);
        pull1.add("model", simpleModel("minecraft:model", "minecraft:item/crossbow_pulling_1"));
        pullEntries.add(pull1);
        JsonObject pull2 = new JsonObject();
        pull2.addProperty("threshold", 1.0);
        pull2.add("model", simpleModel("minecraft:model", "minecraft:item/crossbow_pulling_2"));
        pullEntries.add(pull2);

        JsonObject pullDispatch = new JsonObject();
        pullDispatch.addProperty("type", "minecraft:range_dispatch");
        pullDispatch.addProperty("property", "minecraft:crossbow/pull");
        pullDispatch.add("entries", pullEntries);
        pullDispatch.add("fallback", simpleModel("minecraft:model", "minecraft:item/crossbow_pulling_0"));

        JsonObject standbyOrPulling = new JsonObject();
        standbyOrPulling.addProperty("type", "minecraft:condition");
        standbyOrPulling.addProperty("property", "minecraft:using_item");
        standbyOrPulling.add("on_true", pullDispatch);
        standbyOrPulling.add("on_false", simpleModel("minecraft:model", "minecraft:item/crossbow_standby"));

        JsonArray cases = new JsonArray();
        JsonObject arrowCase = new JsonObject();
        arrowCase.addProperty("when", "arrow");
        arrowCase.add("model", simpleModel("minecraft:model", "minecraft:item/crossbow_arrow"));
        cases.add(arrowCase);
        JsonObject rocketCase = new JsonObject();
        rocketCase.addProperty("when", "rocket");
        rocketCase.add("model", simpleModel("minecraft:model", "minecraft:item/crossbow_firework"));
        cases.add(rocketCase);

        JsonObject root = new JsonObject();
        root.addProperty("type", "minecraft:select");
        root.addProperty("property", "minecraft:charge_type");
        root.add("cases", cases);
        root.add("fallback", standbyOrPulling);
        return root;
    }
}
