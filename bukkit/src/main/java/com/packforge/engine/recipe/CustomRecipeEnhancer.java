package com.packforge.engine.recipe;

import com.packforge.engine.config.PackForgeConfig;
import org.bukkit.Keyed;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.event.inventory.PrepareSmithingEvent;
import org.bukkit.event.inventory.SmithItemEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.Recipe;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Paper-native custom recipe gating, visual preview customization, and post-craft actions.
 */
public final class CustomRecipeEnhancer implements Listener {

    public record RecipeRule(
            String key,
            String condition,
            String denyMessage,
            String previewName,
            List<String> previewLore,
            Integer previewCustomModelData,
            List<String> postCraftActions
    ) {}

    private final NamespacedKey previewMarkerKey = new NamespacedKey("packforge", "recipe_preview");
    private volatile Map<String, RecipeRule> rules = Map.of();

    public void reload(YamlConfiguration cfg) {
        ConfigurationSection sec = cfg.getConfigurationSection("recipes.rules");
        if (sec == null) {
            this.rules = Map.of();
            return;
        }
        Map<String, RecipeRule> loaded = new HashMap<>();
        for (String key : sec.getKeys(false)) {
            ConfigurationSection ruleSec = sec.getConfigurationSection(key);
            if (ruleSec == null) continue;
            Integer cmd = ruleSec.contains("preview-cmd") ? ruleSec.getInt("preview-cmd") : null;
            loaded.put(key.toLowerCase(Locale.ROOT), new RecipeRule(
                    key,
                    ruleSec.getString("condition", ""),
                    ruleSec.getString("deny-message", ""),
                    ruleSec.getString("preview-name", ""),
                    List.copyOf(ruleSec.getStringList("preview-lore")),
                    cmd,
                    List.copyOf(ruleSec.getStringList("post-craft"))
            ));
        }
        this.rules = Collections.unmodifiableMap(loaded);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onPrepareCraft(PrepareItemCraftEvent event) {
        if (this.rules.isEmpty()) return;
        RecipeRule rule = resolveRule(event.getRecipe());
        if (rule == null) return;

        Player player = event.getViewers().isEmpty() ? null : (event.getViewers().getFirst() instanceof Player p ? p : null);
        if (player == null) return;

        if (!rule.condition().isEmpty() && !PackForgeConfig.evaluateCondition(player, rule.condition())) {
            event.getInventory().setResult(null);
            if (!rule.denyMessage().isEmpty()) {
                player.sendActionBar(PackForgeConfig.legacyHex(player, rule.denyMessage()));
            }
            return;
        }

        ItemStack result = event.getInventory().getResult();
        if (result != null && !result.getType().isAir()) {
            event.getInventory().setResult(applyPreview(player, result.clone(), rule));
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onCraftFinish(CraftItemEvent event) {
        if (this.rules.isEmpty() || !(event.getWhoClicked() instanceof Player player)) return;
        RecipeRule rule = resolveRule(event.getRecipe());
        if (rule == null) return;

        if (!rule.condition().isEmpty() && !PackForgeConfig.evaluateCondition(player, rule.condition())) {
            event.setCancelled(true);
            if (!rule.denyMessage().isEmpty()) {
                player.sendMessage(PackForgeConfig.legacyHex(player, rule.denyMessage()));
            }
            return;
        }

        if (!rule.postCraftActions().isEmpty()) {
            PackForgeConfig.executeActions(player, rule.postCraftActions());
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onPrepareSmithing(PrepareSmithingEvent event) {
        if (this.rules.isEmpty()) return;
        RecipeRule rule = resolveRule(event.getInventory().getRecipe());
        if (rule == null) return;

        Player player = event.getViewers().isEmpty() ? null : (event.getViewers().getFirst() instanceof Player p ? p : null);
        if (player == null) return;

        if (!rule.condition().isEmpty() && !PackForgeConfig.evaluateCondition(player, rule.condition())) {
            event.setResult(null);
            if (!rule.denyMessage().isEmpty()) {
                player.sendActionBar(PackForgeConfig.legacyHex(player, rule.denyMessage()));
            }
            return;
        }

        ItemStack result = event.getResult();
        if (result != null && !result.getType().isAir()) {
            event.setResult(applyPreview(player, result.clone(), rule));
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSmithingFinish(SmithItemEvent event) {
        if (this.rules.isEmpty() || !(event.getWhoClicked() instanceof Player player)) return;
        RecipeRule rule = resolveRule(event.getInventory().getRecipe());
        if (rule == null) return;

        if (!rule.condition().isEmpty() && !PackForgeConfig.evaluateCondition(player, rule.condition())) {
            event.setCancelled(true);
            if (!rule.denyMessage().isEmpty()) {
                player.sendMessage(PackForgeConfig.legacyHex(player, rule.denyMessage()));
            }
            return;
        }

        if (!rule.postCraftActions().isEmpty()) {
            PackForgeConfig.executeActions(player, rule.postCraftActions());
        }
    }

    private RecipeRule resolveRule(Recipe recipe) {
        if (!(recipe instanceof Keyed keyed)) return null;
        return this.rules.get(keyed.getKey().asString().toLowerCase(Locale.ROOT));
    }

    private ItemStack applyPreview(Player player, ItemStack item, RecipeRule rule) {
        boolean hasOverride = !rule.previewName().isEmpty()
                || !rule.previewLore().isEmpty()
                || rule.previewCustomModelData() != null;
        if (!hasOverride) return item;

        ItemMeta meta = item.getItemMeta();
        if (meta == null) return item;
        if (!rule.previewName().isEmpty()) {
            meta.setDisplayName(PackForgeConfig.legacyHex(player, rule.previewName()));
        }
        if (!rule.previewLore().isEmpty()) {
            List<String> lore = rule.previewLore().stream()
                    .map(line -> PackForgeConfig.legacyHex(player, line))
                    .toList();
            meta.setLore(lore);
        }
        if (rule.previewCustomModelData() != null) {
            meta.setCustomModelData(rule.previewCustomModelData());
        }
        meta.getPersistentDataContainer().set(this.previewMarkerKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }
}
