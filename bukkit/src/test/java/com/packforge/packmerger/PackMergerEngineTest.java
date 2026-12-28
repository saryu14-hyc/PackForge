package com.packforge.packmerger;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PackMergerEngineTest {

    @TempDir
    Path tempDir;

    @Test
    void mergesLayersGeneratesModernItemsAndPreservesFonts() throws Exception {
        Path packsDir = this.tempDir.resolve("packs");
        Path layerA = packsDir.resolve("01_base");
        Path layerB = packsDir.resolve("02_weapons");

        writeText(layerA.resolve("assets/minecraft/lang/en_us.json"), "{\"item.a\":\"Alpha\"}");
        writeText(layerB.resolve("assets/minecraft/lang/en_us.json"), "{\"item.b\":\"Beta\"}");

        writeText(layerA.resolve("assets/minecraft/models/item/stick.json"),
                "{\"parent\":\"minecraft:item/handheld\",\"overrides\":[{\"predicate\":{\"custom_model_data\":200},\"model\":\"custom/gun_b\"}]}");
        writeText(layerB.resolve("assets/minecraft/models/item/stick.json"),
                "{\"parent\":\"minecraft:item/handheld\",\"overrides\":[{\"predicate\":{\"custom_model_data\":100},\"model\":\"custom/gun_a\"}]}");
        writeText(layerA.resolve("assets/minecraft/items/crossbow.json"),
                "{\"oversized_in_gui\":true,\"model\":{\"type\":\"range_dispatch\",\"property\":\"custom_model_data\",\"index\":0,\"entries\":[{\"threshold\":10000,\"model\":{\"type\":\"model\",\"model\":\"default:item/topaz_crossbow\"}}],\"fallback\":{\"type\":\"model\",\"model\":\"item/crossbow\"}}}");
        writeText(layerB.resolve("assets/minecraft/models/item/crossbow.json"),
                "{\"parent\":\"item/generated\",\"overrides\":[{\"predicate\":{\"custom_model_data\":1},\"model\":\"qualityarmory:gun/p30\"}]}");
        writeText(layerB.resolve("assets/minecraft/models/custom/gun_a.json"),
                "{\"textures\":{\"layer0\":\"custom/gun_a\"}}");
        writeText(layerA.resolve("assets/minecraft/models/custom/gun_b.json"),
                "{\"textures\":{\"layer0\":\"custom/gun_b\"}}");
        writePng(layerB.resolve("assets/minecraft/textures/custom/gun_a.png"), 256, 256);
        writePng(layerA.resolve("assets/minecraft/textures/font/icons.png"), 512, 512);

        Path outputZip = this.tempDir.resolve("out/packforge-merged.zip");
        MergeConfig cfg = new MergeConfig(
                22, 15, 84, "PackForge Test Pack",
                List.of("01_base", "02_weapons"),
                List.of(), MergeConfig.defaultExcludes(),
                true, true, true, true, true, true,
                true, true, true, true,
                128, 64, 9, outputZip, true, null
        );

        MergeReport report = new PackMergerEngine().build(packsDir, cfg);

        assertEquals(List.of("01_base", "02_weapons"), report.sourceLayers());
        assertEquals(40, report.sha1Hex().length());
        assertTrue(Files.isRegularFile(outputZip));
        assertTrue(Files.isRegularFile(outputZip.resolveSibling("packforge-merged.sha1")));
        assertEquals(1, report.resizedPngs().size(), "Only custom/gun_a.png should resize, not font/icons.png");
        assertEquals(1, report.missingTextures().size(), "gun_b references missing custom/gun_b texture");

        try (ZipFile zip = new ZipFile(outputZip.toFile())) {
            ZipEntry langEntry = zip.getEntry("assets/minecraft/lang/en_us.json");
            assertNotNull(langEntry);
            JsonObject lang = JsonParser.parseString(new String(zip.getInputStream(langEntry).readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            assertEquals("Alpha", lang.get("item.a").getAsString());
            assertEquals("Beta", lang.get("item.b").getAsString());

            ZipEntry stickEntry = zip.getEntry("assets/minecraft/models/item/stick.json");
            assertNotNull(stickEntry);
            JsonObject stick = JsonParser.parseString(new String(zip.getInputStream(stickEntry).readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            JsonArray overrides = stick.getAsJsonArray("overrides");
            assertEquals(2, overrides.size());
            assertEquals(100, overrides.get(0).getAsJsonObject().getAsJsonObject("predicate").get("custom_model_data").getAsInt());
            assertEquals(200, overrides.get(1).getAsJsonObject().getAsJsonObject("predicate").get("custom_model_data").getAsInt());

            ZipEntry modernStick = zip.getEntry("assets/minecraft/items/stick.json");
            assertNotNull(modernStick, "Should auto-generate 1.21.4+ items/stick.json from legacy overrides");

            ZipEntry modernCrossbow = zip.getEntry("assets/minecraft/items/crossbow.json");
            assertNotNull(modernCrossbow, "Should retain modern items/crossbow.json");
            JsonObject crossbow = JsonParser.parseString(new String(zip.getInputStream(modernCrossbow).readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            JsonArray cbEntries = crossbow.getAsJsonObject("model").getAsJsonArray("entries");
            assertEquals(2, cbEntries.size(), "Should merge legacy CMD 1 with modern CMD 10000");
            assertEquals(1, cbEntries.get(0).getAsJsonObject().get("threshold").getAsInt());
            assertEquals(10000, cbEntries.get(1).getAsJsonObject().get("threshold").getAsInt());

            ZipEntry atlasEntry = zip.getEntry("assets/minecraft/atlases/blocks.json");
            assertNotNull(atlasEntry, "Should auto-register custom/ texture directory in blocks.json atlas");

            BufferedImage fontImg = ImageIO.read(zip.getInputStream(zip.getEntry("assets/minecraft/textures/font/icons.png")));
            assertEquals(512, fontImg.getWidth());

            BufferedImage gunImg = ImageIO.read(zip.getInputStream(zip.getEntry("assets/minecraft/textures/custom/gun_a.png")));
            assertEquals(128, gunImg.getWidth());
        }
    }

    private static void writeText(Path path, String content) throws Exception {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }

    private static void writePng(Path path, int w, int h) throws Exception {
        Files.createDirectories(path.getParent());
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        Files.write(path, out.toByteArray());
    }
}
