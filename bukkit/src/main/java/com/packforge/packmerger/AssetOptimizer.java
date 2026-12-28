package com.packforge.packmerger;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.imageio.ImageIO;
import java.awt.AlphaComposite;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;

/**
 * Minifies resource-pack JSONs, strips editor comments, and resizes oversized PNG textures while preserving pixel art & fonts.
 */
public final class AssetOptimizer {

    private static final Gson COMPACT_GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private AssetOptimizer() {}

    public record PngResult(byte[] bytes, String resizedNote, String malformedReason) {}

    public static byte[] optimizeJson(byte[] rawBytes, boolean minify, boolean stripComments) {
        if (!minify && !stripComments) {
            return rawBytes;
        }
        try {
            String text = new String(rawBytes, StandardCharsets.UTF_8);
            JsonElement element = JsonParser.parseString(text);
            if (stripComments) {
                element = stripCommentFields(element);
            }
            Gson serializer = minify ? COMPACT_GSON : PRETTY_GSON;
            return serializer.toJson(element).getBytes(StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            return rawBytes;
        }
    }

    private static JsonElement stripCommentFields(JsonElement element) {
        if (element.isJsonObject()) {
            JsonObject out = new JsonObject();
            for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet()) {
                if ("__comment".equals(entry.getKey())) continue;
                out.add(entry.getKey(), stripCommentFields(entry.getValue()));
            }
            return out;
        }
        if (element.isJsonArray()) {
            JsonArray out = new JsonArray();
            for (JsonElement child : element.getAsJsonArray()) {
                out.add(stripCommentFields(child));
            }
            return out;
        }
        return element;
    }

    public static PngResult optimizePng(
            String path,
            byte[] rawBytes,
            boolean hasMcmeta,
            boolean optimizePng,
            int maxTextureSize,
            int maxAnimatedFrameWidth,
            boolean skipFontResize
    ) {
        BufferedImage image;
        try {
            image = ImageIO.read(new ByteArrayInputStream(rawBytes));
        } catch (Exception ex) {
            return new PngResult(rawBytes, null, path + " gagal dibaca ImageIO (" + ex.getMessage() + ")");
        }
        if (image == null) {
            return new PngResult(rawBytes, null, path + " bukan format PNG yang didukung ImageIO");
        }
        if (!optimizePng) {
            return new PngResult(rawBytes, null, null);
        }

        int w = image.getWidth();
        int h = image.getHeight();
        boolean isFontTexture = skipFontResize && path.toLowerCase(Locale.ROOT).contains("/textures/font/");
        boolean isAnimatedStrip = hasMcmeta || h > w * 2;

        int targetW = w;
        if (!isFontTexture) {
            if (isAnimatedStrip && h >= 1024 && maxAnimatedFrameWidth > 0) {
                targetW = Math.min(w, maxAnimatedFrameWidth);
            } else if (maxTextureSize > 0 && (w > maxTextureSize || (!isAnimatedStrip && h > maxTextureSize))) {
                targetW = w >= h
                        ? Math.min(w, maxTextureSize)
                        : Math.max(1, (int) Math.round((double) w * maxTextureSize / h));
            }
        }

        BufferedImage working = image;
        String note = null;
        if (targetW < w) {
            double scale = (double) targetW / (double) w;
            int newW = Math.max(1, (int) Math.round(w * scale));
            int newH = Math.max(1, (int) Math.round(h * scale));
            BufferedImage scaled = new BufferedImage(newW, newH, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = scaled.createGraphics();
            g.setComposite(AlphaComposite.Src);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
            g.drawImage(image, 0, 0, newW, newH, null);
            g.dispose();
            working = scaled;
            note = path + " (" + w + "x" + h + " -> " + newW + "x" + newH + ")";
        }

        byte[] reencoded = null;
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            if (ImageIO.write(working, "png", out)) {
                reencoded = out.toByteArray();
            }
        } catch (Exception ignored) {
            // Keep original bytes if ImageIO re-encode throws.
        }

        if (reencoded != null && (note != null || reencoded.length < rawBytes.length)) {
            return new PngResult(reencoded, note, null);
        }
        return new PngResult(rawBytes, null, null);
    }
}
