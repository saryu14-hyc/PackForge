package com.packforge.engine.perf;

import net.momirealms.craftengine.bukkit.api.BukkitAdaptor;
import net.momirealms.craftengine.bukkit.plugin.user.BukkitServerPlayer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Interaction;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Paper-native entity distance culling using {@link Player#hideEntity(Plugin, Entity)} and
 * {@link Player#showEntity(Plugin, Entity)} for Display, ArmorStand, and Interaction furniture props.
 */
public final class EntityVisibilityTask implements Runnable {

    private final Plugin plugin;
    private final Map<UUID, Set<UUID>> hiddenByPlayer = new HashMap<>();
    private volatile boolean enabled = true;
    private volatile double viewDistanceSq = 48.0 * 48.0;
    private volatile long intervalTicks = 10L;
    private BukkitTask scheduledTask;

    public EntityVisibilityTask(Plugin plugin) {
        this.plugin = plugin;
    }

    public synchronized void reloadAndStart(YamlConfiguration cfg) {
        stop();
        this.enabled = cfg.getBoolean("entity-visibility.enabled", true);
        double dist = Math.max(8.0, cfg.getDouble("entity-visibility.view-distance", 48.0));
        this.viewDistanceSq = dist * dist;
        this.intervalTicks = Math.max(2L, cfg.getLong("entity-visibility.check-interval-ticks", 10L));
        if (this.enabled) {
            this.scheduledTask = Bukkit.getScheduler().runTaskTimer(this.plugin, this, this.intervalTicks, this.intervalTicks);
        }
    }

    public synchronized void stop() {
        if (this.scheduledTask != null) {
            this.scheduledTask.cancel();
            this.scheduledTask = null;
        }
        revealAll();
        this.hiddenByPlayer.clear();
    }

    @Override
    public void run() {
        if (!this.enabled) return;
        for (Player player : Bukkit.getOnlinePlayers()) {
            boolean playerWantsCulling = true;
            double scale = 1.0;
            try {
                BukkitServerPlayer cePlayer = BukkitAdaptor.adapt(player);
                if (cePlayer != null) {
                    playerWantsCulling = cePlayer.enableEntityCulling();
                    scale = Math.max(0.25, cePlayer.entityCullingDistanceScale());
                }
            } catch (Throwable ignored) {
                // Default to enabled culling if player hasn't finished session init.
            }

            Set<UUID> hidden = this.hiddenByPlayer.computeIfAbsent(player.getUniqueId(), k -> new HashSet<>());
            if (!playerWantsCulling) {
                if (!hidden.isEmpty()) {
                    revealForPlayer(player, hidden);
                }
                continue;
            }

            double maxDistSq = this.viewDistanceSq * scale * scale;
            double scanRadius = Math.sqrt(maxDistSq) + 24.0;
            Location playerLoc = player.getLocation();

            for (Entity entity : player.getNearbyEntities(scanRadius, scanRadius, scanRadius)) {
                if (!isCullableVisualEntity(entity)) continue;
                double dSq = entity.getLocation().distanceSquared(playerLoc);
                UUID eid = entity.getUniqueId();
                if (dSq > maxDistSq) {
                    if (hidden.add(eid)) {
                        player.hideEntity(this.plugin, entity);
                    }
                } else if (hidden.remove(eid)) {
                    player.showEntity(this.plugin, entity);
                }
            }
        }
    }

    private static boolean isCullableVisualEntity(Entity entity) {
        return entity instanceof Display || entity instanceof ArmorStand || entity instanceof Interaction;
    }

    private void revealForPlayer(Player player, Set<UUID> hidden) {
        for (UUID eid : hidden) {
            Entity entity = Bukkit.getEntity(eid);
            if (entity != null && entity.isValid()) {
                player.showEntity(this.plugin, entity);
            }
        }
        hidden.clear();
    }

    private void revealAll() {
        for (Map.Entry<UUID, Set<UUID>> entry : this.hiddenByPlayer.entrySet()) {
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player != null && player.isOnline()) {
                revealForPlayer(player, entry.getValue());
            }
        }
    }
}
