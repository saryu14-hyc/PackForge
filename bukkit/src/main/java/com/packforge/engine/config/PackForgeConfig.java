package com.packforge.engine.config;

import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.momirealms.craftengine.core.util.AdventureHelper;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.DoubleSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Shared configuration loader, placeholder/condition evaluator, and action dispatcher
 * used across {@code com.packforge.*} modules.
 */
public final class PackForgeConfig {

    private static final LegacyComponentSerializer LEGACY_HEX = LegacyComponentSerializer.builder()
            .hexColors()
            .useUnusualXRepeatedCharacterHexFormat()
            .build();

    private PackForgeConfig() {}

    public static YamlConfiguration loadOrCopyDefault(Plugin plugin, String fileName) {
        Path dataDir = plugin.getDataFolder().toPath();
        try {
            Files.createDirectories(dataDir);
        } catch (IOException e) {
            plugin.getLogger().warning("[PackForge] Failed creating plugin folder: " + e.getMessage());
        }
        Path target = dataDir.resolve(fileName);
        if (!Files.exists(target)) {
            try (InputStream in = plugin.getResource(fileName)) {
                if (in != null) {
                    Files.copy(in, target);
                }
            } catch (IOException e) {
                plugin.getLogger().warning("[PackForge] Failed copying default " + fileName + ": " + e.getMessage());
            }
        }
        return YamlConfiguration.loadConfiguration(target.toFile());
    }

    public static String applyPlaceholders(Player player, String raw) {
        if (raw == null || raw.isEmpty()) return "";
        if (player == null) return raw;
        String text = raw.replace("%player%", player.getName())
                .replace("%player_name%", player.getName())
                .replace("%world%", player.getWorld().getName());
        if (Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            try {
                Class<?> papiClass = Class.forName("me.clip.placeholderapi.PlaceholderAPI");
                Method setPlaceholders = papiClass.getMethod("setPlaceholders", Player.class, String.class);
                Object replaced = setPlaceholders.invoke(null, player, text);
                if (replaced instanceof String str) {
                    text = str;
                }
            } catch (Throwable ignored) {
                // Keep built-in placeholders if PlaceholderAPI hook fails.
            }
        }
        return text;
    }

    /**
     * Parses MiniMessage via CraftEngine's bundled Sparrow engine and serializes to Paper-safe legacy hex format.
     */
    public static String legacyHex(Player player, String raw) {
        String resolved = applyPlaceholders(player, raw);
        return LEGACY_HEX.serialize(AdventureHelper.miniMessage().deserialize(resolved));
    }

    public static boolean evaluateCondition(Player player, String expression) {
        return evaluateCondition(
                expression,
                player::hasPermission,
                () -> player.getWorld().getName(),
                () -> queryVaultBalance(player),
                key -> applyPlaceholders(player, key)
        );
    }

    /**
     * Evaluates boolean condition expressions supporting {@code &&}, {@code ||}, {@code !},
     * {@code has_perm:}, {@code not_perm:}, {@code world:}, {@code job:}, and {@code balance>=}.
     */
    public static boolean evaluateCondition(
            String expression,
            Predicate<String> hasPerm,
            Supplier<String> worldName,
            DoubleSupplier balanceSupplier,
            UnaryOperator<String> placeholderFn
    ) {
        if (expression == null || expression.isBlank()) return true;
        String[] orClauses = expression.split("\\|\\|");
        for (String orClause : orClauses) {
            boolean allAnd = true;
            for (String token : orClause.split("&&")) {
                if (!evaluateSingleTerm(token.trim(), hasPerm, worldName, balanceSupplier, placeholderFn)) {
                    allAnd = false;
                    break;
                }
            }
            if (allAnd) return true;
        }
        return false;
    }

    private static boolean evaluateSingleTerm(
            String term,
            Predicate<String> hasPerm,
            Supplier<String> worldName,
            DoubleSupplier balanceSupplier,
            UnaryOperator<String> placeholderFn
    ) {
        if (term.isEmpty()) return true;
        if (term.startsWith("!")) {
            return !evaluateSingleTerm(term.substring(1).trim(), hasPerm, worldName, balanceSupplier, placeholderFn);
        }
        String lower = term.toLowerCase(Locale.ROOT);
        if (lower.startsWith("has_perm:") || lower.startsWith("perm:")) {
            String perm = term.substring(term.indexOf(':') + 1).trim();
            return hasPerm.test(perm);
        }
        if (lower.startsWith("not_perm:")) {
            String perm = term.substring("not_perm:".length()).trim();
            return !hasPerm.test(perm);
        }
        if (lower.startsWith("world:")) {
            String expected = term.substring("world:".length()).trim();
            return worldName.get().equalsIgnoreCase(expected);
        }
        if (lower.startsWith("job:")) {
            String expectedJob = term.substring("job:".length()).trim();
            if (hasPerm.test("packforge.job." + expectedJob.toLowerCase(Locale.ROOT))) {
                return true;
            }
            String activeJob = placeholderFn.apply("%jobsr_user_jobs%");
            return activeJob.toLowerCase(Locale.ROOT).contains(expectedJob.toLowerCase(Locale.ROOT));
        }
        if (lower.startsWith("balance>=")) {
            try {
                double required = Double.parseDouble(term.substring("balance>=".length()).trim());
                return balanceSupplier.getAsDouble() >= required;
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        return Boolean.parseBoolean(placeholderFn.apply(term));
    }

    private static double queryVaultBalance(Player player) {
        try {
            Class<?> econClass = Class.forName("net.milkbowl.vault.economy.Economy");
            Object registration = Bukkit.getServicesManager().getRegistration(econClass);
            if (registration == null) return 0.0;
            Method getProvider = registration.getClass().getMethod("getProvider");
            Object econ = getProvider.invoke(registration);
            if (econ == null) return 0.0;
            try {
                Method getBalance = econClass.getMethod("getBalance", org.bukkit.OfflinePlayer.class);
                Object val = getBalance.invoke(econ, player);
                return val instanceof Number n ? n.doubleValue() : 0.0;
            } catch (NoSuchMethodException ignored) {
                Method getBalance = econClass.getMethod("getBalance", String.class);
                Object val = getBalance.invoke(econ, player.getName());
                return val instanceof Number n ? n.doubleValue() : 0.0;
            }
        } catch (Throwable ignored) {
            return 0.0;
        }
    }

    public static void executeActions(Player player, List<String> actions) {
        if (actions == null || actions.isEmpty()) return;
        for (String raw : actions) {
            if (raw == null || raw.isBlank()) continue;
            String trimmed = raw.trim();
            if (trimmed.startsWith("[console]")) {
                String cmd = applyPlaceholders(player, trimmed.substring("[console]".length()).trim());
                if (!cmd.isEmpty()) {
                    Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd);
                }
            } else if (trimmed.startsWith("[player]")) {
                String cmd = applyPlaceholders(player, trimmed.substring("[player]".length()).trim());
                if (!cmd.isEmpty()) {
                    player.performCommand(cmd);
                }
            } else if (trimmed.startsWith("[message]")) {
                String msg = trimmed.substring("[message]".length()).trim();
                player.sendMessage(legacyHex(player, msg));
            } else if (trimmed.startsWith("[sound]")) {
                String soundKey = trimmed.substring("[sound]".length()).trim().toLowerCase(Locale.ROOT);
                if (!soundKey.isEmpty()) {
                    player.playSound(player.getLocation(), soundKey, 1.0f, 1.0f);
                }
            }
        }
    }

    public static UUID deterministicUuid(String seed) {
        return UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8));
    }
}
