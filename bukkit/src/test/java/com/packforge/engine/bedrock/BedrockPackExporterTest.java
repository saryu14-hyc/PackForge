package com.packforge.engine.bedrock;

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
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BedrockPackExporterTest {

    @TempDir
    Path tempDir;

    @Test
    void exportsLegacyOverridesToGeyserV2AndMcpack() throws Exception {
        Path javaZip = this.tempDir.resolve("java-pack.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(javaZip), StandardCharsets.UTF_8)) {
            putText(zos, "assets/minecraft/models/item/paper.json",
                    "{\"parent\":\"minecraft:item/generated\",\"overrides\":[{\"predicate\":{\"custom_model_data\":77},\"model\":\"packforge:item/police_badge\"}]}");
            putText(zos, "assets/packforge/models/item/police_badge.json",
                    "{\"parent\":\"minecraft:item/generated\",\"textures\":{\"layer0\":\"packforge:item/police_badge\"}}");
            putPng(zos, "assets/packforge/textures/item/police_badge.png", 16, 16);
        }

        Path outDir = this.tempDir.resolve("bedrock_out");
        BedrockPackExporter.ExportResult res = new BedrockPackExporter().export(
                javaZip, outDir, "PackForge Bedrock", "Test Bedrock Pack", null, null
        );

        assertEquals(1, res.mappedItems());
        assertEquals(1, res.copiedTextures());
        assertTrue(Files.isRegularFile(res.mappingsJsonPath()));
        assertTrue(Files.isRegularFile(res.mcpackPath()));

        JsonObject mappings = JsonParser.parseString(Files.readString(res.mappingsJsonPath(), StandardCharsets.UTF_8)).getAsJsonObject();
        assertEquals(2, mappings.get("format_version").getAsInt());
        JsonArray paperArr = mappings.getAsJsonObject("items").getAsJsonArray("minecraft:paper");
        assertNotNull(paperArr);
        JsonObject first = paperArr.get(0).getAsJsonObject();
        assertEquals("geyser_custom:paper_cmd_77", first.get("bedrock_identifier").getAsString());
        assertEquals("minecraft:paper", first.get("model").getAsString());
        JsonObject pred = first.getAsJsonArray("predicate").get(0).getAsJsonObject();
        assertEquals("range_dispatch", pred.get("type").getAsString());
        assertEquals("custom_model_data", pred.get("property").getAsString());
        assertEquals(77, pred.get("threshold").getAsInt());
        assertEquals("paper_cmd_77", first.getAsJsonObject("bedrock_options").get("icon").getAsString());

        try (ZipFile mcpack = new ZipFile(res.mcpackPath().toFile())) {
            assertNotNull(mcpack.getEntry("manifest.json"));
            assertNotNull(mcpack.getEntry("textures/item_texture.json"));
            assertNotNull(mcpack.getEntry("textures/packforge/paper_cmd_77.png"));
        }
    }

    private static void putText(ZipOutputStream zos, String path, String content) throws Exception {
        zos.putNextEntry(new ZipEntry(path));
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }

    private static void putPng(ZipOutputStream zos, String path, int w, int h) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        zos.putNextEntry(new ZipEntry(path));
        zos.write(out.toByteArray());
        zos.closeEntry();
    }
}
