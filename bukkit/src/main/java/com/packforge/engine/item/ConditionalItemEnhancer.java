package com.packforge.engine.item;

import com.packforge.engine.config.PackForgeConfig;
import net.momirealms.craftengine.bukkit.api.CraftEngineItems;
import net.momirealms.craftengine.core.util.Key;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Paper-native conditional item visuals and interactive right-click/consume actions
 * defined under {@code items.rules} in {@code packforge_engine.yml}.
 */
public final class ConditionalItemEnhancer implements Listener {

    public record ConditionVariant(
            String id,
            String check,
            String name,
            List<String> lore,
            Integer customModelData,
            Boolean glow
    ) {}

    public record ItemRule(
            String key,
            long cooldownMs,
            List<String> rightClickActions,
            List<String> consumeActions,
            List<ConditionVariant> variants
    ) {}

    private static final String NAMESPACE = "packforge";

    private final Plugin plugin;
    private final NamespacedKey itemIdKey;
    private final NamespacedKey baseCmdKey;
    private final NamespacedKey glowAppliedKey;
    private final Map<UUID, Long> actionCooldowns = new ConcurrentHashMap<>();
    private volatile Map<String, ItemRule> rules = Map.of();

    public ConditionalItemEnhancer(Plugin plugin) {
        this.plugin = plugin;
        this.itemIdKey = new NamespacedKey(NAMESPACE, "item_id");
        this.baseCmdKey = new NamespacedKey(NAMESPACE, "base_cmd");
        this.glowAppliedKey = new NamespacedKey(NAMESPACE, "glow_applied");
    }

    public void reload(YamlConfiguration cfg) {
        this.rules = parseRules(cfg.getConfigurationSection("items.rules"));
    }

    public static Map<String, ItemRule> parseRules(ConfigurationSection root) {
        if (root == null) return Map.of();
        Map<String, ItemRule> loaded = new HashMap<>();
        for (String itemKey : root.getKeys(false)) {
            ConfigurationSection sec = root.getConfigurationSection(itemKey);
            if (sec == null) continue;
            ConfigurationSection actSec = sec.getConfigurationSection("actions");
            long cooldownMs = actSec != null ? Math.max(0L, actSec.getLong("cooldown-ms", 500L)) : 500L;
            List<String> rightClick = actSec != null ? List.copyOf(actSec.getStringList("right-click")) : List.of();
            List<String> consume = actSec != null ? List.copyOf(actSec.getStringList("consume")) : List.of();

            List<ConditionVariant> variants = new ArrayList<>();
            for (Map<?, ?> rawMap : sec.getMapList("conditions")) {
                String id = asString(rawMap.get("id"), "default");
                String check = asString(rawMap.get("check"), "");
                String name = rawMap.get("name") != null ? rawMap.get("name").toString() : null;
                List<String> lore = toStringList(rawMap.get("lore"));
                Integer cmd = rawMap.get("custom-model-data") instanceof Number n ? n.intValue() : null;
                Boolean glow = rawMap.get("glow") instanceof Boolean b ? b : null;
                variants.add(new ConditionVariant(id, check, name, lore, cmd, glow));
            }
            loaded.put(itemKey.toLowerCase(Locale.ROOT), new ItemRule(itemKey, cooldownMs, rightClick, consume, List.copyOf(variants)));
        }
        return Collections.unmodifiableMap(loaded);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        if (this.rules.isEmpty()) return;
        Bukkit.getScheduler().runTaskLater(this.plugin, () -> {
            if (event.getPlayer().isOnline()) {
                refreshInventory(event.getPlayer(), event.getPlayer().getInventory());
            }
        }, 5L);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryOpen(InventoryOpenEvent event) {
        if (this.rules.isEmpty() || !(event.getPlayer() instanceof Player player)) return;
        refreshInventory(player, event.getInventory());
        refreshInventory(player, player.getInventory());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onItemHeld(PlayerItemHeldEvent event) {
        if (this.rules.isEmpty()) return;
        ItemStack stack = event.getPlayer().getInventory().getItem(event.getNewSlot());
        applyMatchingRule(event.getPlayer(), stack);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        if (this.rules.isEmpty() || !(event.getEntity() instanceof Player player)) return;
        applyMatchingRule(player, event.getItem().getItemStack());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCraft(CraftItemEvent event) {
        if (this.rules.isEmpty() || !(event.getWhoClicked() instanceof Player player)) return;
        applyMatchingRule(player, event.getCurrentItem());
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onInteract(PlayerInteractEvent event) {
        Action action = event.getAction();
        if (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK) return;
        ItemStack stack = event.getItem();
        if (stack == null || stack.getType().isAir()) return;

        ItemRule rule = findRule(stack);
        if (rule == null || rule.rightClickActions().isEmpty()) return;
        Player player = event.getPlayer();
        if (!tryAcquireCooldown(player.getUniqueId(), rule.cooldownMs())) return;
        PackForgeConfig.executeActions(player, rule.rightClickActions());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onConsume(PlayerItemConsumeEvent event) {
        ItemRule rule = findRule(event.getItem());
        if (rule == null || rule.consumeActions().isEmpty()) return;
        PackForgeConfig.executeActions(event.getPlayer(), rule.consumeActions());
    }

    public void refreshInventory(Player player, Inventory inventory) {
        if (inventory == null) return;
        for (int i = 0; i < inventory.getSize(); i++) {
            ItemStack item = inventory.getItem(i);
            if (item != null && !item.getType().isAir()) {
                if (applyMatchingRule(player, item)) {
                    inventory.setItem(i, item);
                }
            }
        }
    }

    public boolean applyMatchingRule(Player player, ItemStack stack) {
        if (stack == null || stack.getType().isAir()) return false;
        ItemRule rule = findRule(stack);
        if (rule == null || rule.variants().isEmpty()) return false;

        ConditionVariant matched = null;
        for (ConditionVariant variant : rule.variants()) {
            if (PackForgeConfig.evaluateCondition(player, variant.check())) {
                matched = variant;
                break;
            }
        }
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) return false;
        PersistentDataContainer pdc = meta.getPersistentDataContainer();

        if (!pdc.has(this.baseCmdKey, PersistentDataType.INTEGER) && meta.hasCustomModelData()) {
            pdc.set(this.baseCmdKey, PersistentDataType.INTEGER, meta.getCustomModelData());
        }

        boolean changed = false;
        if (matched == null) {
            Integer baseCmd = pdc.get(this.baseCmdKey, PersistentDataType.INTEGER);
            if (baseCmd != null && (!meta.hasCustomModelData() || meta.getCustomModelData() != baseCmd)) {
                meta.setCustomModelData(baseCmd);
                changed = true;
            }
            if (pdc.has(this.glowAppliedKey, PersistentDataType.BYTE)) {
                meta.removeEnchant(Enchantment.UNBREAKING);
                meta.removeItemFlags(ItemFlag.HIDE_ENCHANTS);
                pdc.remove(this.glowAppliedKey);
                changed = true;
            }
        } else {
            if (matched.name() != null) {
                meta.setDisplayName(PackForgeConfig.legacyHex(player, matched.name()));
                changed = true;
            }
            if (!matched.lore().isEmpty()) {
                List<String> loreLines = new ArrayList<>(matched.lore().size());
                for (String line : matched.lore()) {
                    loreLines.add(PackForgeConfig.legacyHex(player, line));
                }
                meta.setLore(loreLines);
                changed = true;
            }
            if (matched.customModelData() != null) {
                meta.setCustomModelData(matched.customModelData());
                changed = true;
            }
            if (Boolean.TRUE.equals(matched.glow())) {
                if (!meta.hasEnchants()) {
                    meta.addEnchant(Enchantment.UNBREAKING, 1, true);
                    meta.addItemFlags(ItemFlag.HIDE_ENCHANTS);
                    pdc.set(this.glowAppliedKey, PersistentDataType.BYTE, (byte) 1);
                    changed = true;
                }
            } else if (Boolean.FALSE.equals(matched.glow()) && pdc.has(this.glowAppliedKey, PersistentDataType.BYTE)) {
                meta.removeEnchant(Enchantment.UNBREAKING);
                meta.removeItemFlags(ItemFlag.HIDE_ENCHANTS);
                pdc.remove(this.glowAppliedKey);
                changed = true;
            }
        }
        if (changed) {
            stack.setItemMeta(meta);
        }
        return changed;
    }

    public ItemRule findRule(ItemStack stack) {
        if (this.rules.isEmpty() || stack == null || stack.getType().isAir()) return null;

        try {
            Key ceKey = CraftEngineItems.getCustomItemId(stack);
            if (ceKey != null) {
                ItemRule rule = this.rules.get(ceKey.asString().toLowerCase(Locale.ROOT));
                if (rule != null) return rule;
            }
        } catch (Throwable ignored) {
            // CraftEngine registry might be inactive during unit tests.
        }

        ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            String customId = meta.getPersistentDataContainer().get(this.itemIdKey, PersistentDataType.STRING);
            if (customId != null) {
                ItemRule rule = this.rules.get(customId.toLowerCase(Locale.ROOT));
                if (rule != null) return rule;
            }
            Integer baseCmd = meta.getPersistentDataContainer().get(this.baseCmdKey, PersistentDataType.INTEGER);
            int cmd = baseCmd != null ? baseCmd : (meta.hasCustomModelData() ? meta.getCustomModelData() : -1);
            if (cmd > 0) {
                ItemRule cmdRule = this.rules.get((stack.getType().name() + "#" + cmd).toLowerCase(Locale.ROOT));
                if (cmdRule != null) return cmdRule;
            }
        }

        return this.rules.get(stack.getType().name().toLowerCase(Locale.ROOT));
    }

    private boolean tryAcquireCooldown(UUID uuid, long cooldownMs) {
        if (cooldownMs <= 0L) return true;
        long now = System.currentTimeMillis();
        Long prev = this.actionCooldowns.get(uuid);
        if (prev != null && now - prev < cooldownMs) {
            return false;
        }
        this.actionCooldowns.put(uuid, now);
        return true;
    }

    private static String asString(Object raw, String fallback) {
        return raw != null ? raw.toString() : fallback;
    }

    private static List<String> toStringList(Object raw) {
        if (!(raw instanceof List<?> list)) return List.of();
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item != null) out.add(item.toString());
        }
        return List.copyOf(out);
    }
}
