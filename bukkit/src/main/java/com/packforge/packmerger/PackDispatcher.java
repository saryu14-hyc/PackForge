package com.packforge.packmerger;

import com.packforge.engine.config.PackForgeConfig;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Sends merged resource packs to eligible Java players with Floodgate & ViaVersion filtering
 * and multi-version Paper API compatibility (1.20.4 through 1.21+).
 */
public final class PackDispatcher implements Listener {

    private final Plugin plugin;
    private final Supplier<DispatchState> stateSupplier;
    private final Map<UUID, UUID> lastSentPackIds = new ConcurrentHashMap<>();

    public record DispatchState(
            boolean sendOnJoin,
            String publicUrl,
            String sha1Hex,
            long delayTicks,
            boolean required,
            boolean clearPreviousPacks,
            boolean kickOnDecline,
            String kickMessageMiniMessage,
            String promptMiniMessage,
            boolean skipBedrock,
            Set<String> excludedVersions,
            Set<String> excludedPlayers
    ) {
        public DispatchState(
                boolean sendOnJoin,
                String publicUrl,
                String sha1Hex,
                long delayTicks,
                boolean required,
                boolean clearPreviousPacks,
                boolean kickOnDecline,
                String kickMessageMiniMessage,
                String promptMiniMessage,
                boolean skipBedrock,
                Set<String> excludedVersions
        ) {
            this(
                    sendOnJoin, publicUrl, sha1Hex, delayTicks, required,
                    clearPreviousPacks, kickOnDecline, kickMessageMiniMessage,
                    promptMiniMessage, skipBedrock, excludedVersions, Set.of()
            );
        }

        public byte[] sha1Bytes() {
            if (this.sha1Hex == null || this.sha1Hex.length() != 40) return null;
            byte[] out = new byte[20];
            for (int i = 0; i < 20; i++) {
                out[i] = (byte) Integer.parseInt(this.sha1Hex.substring(i * 2, i * 2 + 2), 16);
            }
            return out;
        }

        public DispatchState withSha1(String newSha1) {
            return new DispatchState(
                    this.sendOnJoin, this.publicUrl, newSha1, this.delayTicks, this.required,
                    this.clearPreviousPacks, this.kickOnDecline, this.kickMessageMiniMessage,
                    this.promptMiniMessage, this.skipBedrock, this.excludedVersions, this.excludedPlayers
            );
        }
    }

    public PackDispatcher(Plugin plugin, Supplier<DispatchState> stateSupplier) {
        this.plugin = plugin;
        this.stateSupplier = stateSupplier;
    }

    @EventHandler(priority = EventPriority.NORMAL)
    public void onJoin(PlayerJoinEvent event) {
        DispatchState state = this.stateSupplier.get();
        if (state == null || !state.sendOnJoin() || state.publicUrl().isBlank()) return;
        Player player = event.getPlayer();
        if (isExcludedPlayer(player, state.excludedPlayers())) {
            this.plugin.getLogger().info("[Dispatch] Skipping pack for excluded player " + player.getName());
            return;
        }
        if (!shouldSendTo(player, state)) return;

        if (state.delayTicks() <= 0L) {
            sendToPlayer(player, state);
        } else {
            Bukkit.getScheduler().runTaskLater(this.plugin, () -> {
                if (player.isOnline()) sendToPlayer(player, state);
            }, state.delayTicks());
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        this.lastSentPackIds.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onPackStatus(PlayerResourcePackStatusEvent event) {
        UUID packId = extractPackId(event);
        UUID expected = this.lastSentPackIds.get(event.getPlayer().getUniqueId());
        if (packId != null && expected != null && !packId.equals(expected)) {
            return;
        }
        this.plugin.getLogger().info("[PackStatus] " + event.getPlayer().getName()
                + " -> " + event.getStatus() + (packId != null ? " (id=" + packId + ")" : ""));
        if (event.getStatus() == PlayerResourcePackStatusEvent.Status.DECLINED) {
            DispatchState state = this.stateSupplier.get();
            if (state != null && state.kickOnDecline()) {
                event.getPlayer().kickPlayer(PackForgeConfig.legacyHex(event.getPlayer(), state.kickMessageMiniMessage()));
            }
        }
    }

    public boolean shouldSendTo(Player player, DispatchState state) {
        if (state.skipBedrock() && isBedrockPlayer(player)) return false;
        if (isExcludedPlayer(player, state.excludedPlayers())) return false;
        if (!state.excludedVersions().isEmpty()) {
            Integer protocol = resolveViaProtocol(player);
            if (protocol != null && state.excludedVersions().contains(protocol.toString())) {
                return false;
            }
        }
        return true;
    }

    private boolean isExcludedPlayer(Player player, Set<String> excludedPlayers) {
        if (excludedPlayers == null || excludedPlayers.isEmpty()) return false;
        if (excludedPlayers.contains(player.getName().toLowerCase(Locale.ROOT))) return true;
        return excludedPlayers.contains(player.getUniqueId().toString().toLowerCase(Locale.ROOT));
    }

    public boolean sendToPlayer(Player player, DispatchState state) {
        if (state.publicUrl().isBlank()) return false;
        byte[] hash = state.sha1Bytes();
        if (hash == null) {
            this.plugin.getLogger().warning("[Dispatch] Pack SHA-1 not ready while sending to " + player.getName());
            return false;
        }
        String legacyPrompt = PackForgeConfig.legacyHex(player, state.promptMiniMessage());
        try {
            UUID packId = UUID.nameUUIDFromBytes(state.sha1Hex().getBytes(StandardCharsets.UTF_8));
            if (state.clearPreviousPacks()) {
                invokeNoThrow(player, "clearResourcePacks");
            }
            UUID previousId = this.lastSentPackIds.put(player.getUniqueId(), packId);
            if (!state.clearPreviousPacks() && previousId != null && !previousId.equals(packId)) {
                try {
                    Method remove = player.getClass().getMethod("removeResourcePacks", UUID[].class);
                    remove.invoke(player, (Object) new UUID[]{previousId});
                } catch (Exception ignored) {
                    // Older Paper 1.20.1/1.20.2 may not expose UUID resource pack removal.
                }
            }
            String shortSha = state.sha1Hex().substring(0, Math.min(8, state.sha1Hex().length()));
            this.plugin.getLogger().info("[Dispatch] Sending pack sha1=" + shortSha + " id=" + packId + " to " + player.getName());

            try {
                Method stringMethod = player.getClass().getMethod(
                        "setResourcePack", UUID.class, String.class, byte[].class, String.class, boolean.class
                );
                stringMethod.invoke(player, packId, state.publicUrl(), hash, legacyPrompt, state.required());
                return true;
            } catch (NoSuchMethodException ignored) {
                player.setResourcePack(state.publicUrl(), hash, legacyPrompt, state.required());
                return true;
            }
        } catch (Exception ex) {
            this.plugin.getLogger().warning("Failed sending resource pack to " + player.getName() + ": " + ex.getMessage());
            return false;
        }
    }

    private UUID extractPackId(PlayerResourcePackStatusEvent event) {
        try {
            Object raw = event.getClass().getMethod("getID").invoke(event);
            return raw instanceof UUID uuid ? uuid : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private void invokeNoThrow(Object target, String methodName) {
        try {
            target.getClass().getMethod(methodName).invoke(target);
        } catch (Exception ignored) {
            // Optional Paper API.
        }
    }

    private boolean isBedrockPlayer(Player player) {
        if (player.getName().startsWith(".")) return true;
        try {
            Class<?> apiClass = Class.forName("org.geysermc.floodgate.api.FloodgateApi");
            Object instance = apiClass.getMethod("getInstance").invoke(null);
            Object res = apiClass.getMethod("isFloodgatePlayer", UUID.class).invoke(instance, player.getUniqueId());
            return Boolean.TRUE.equals(res);
        } catch (Exception ignored) {
            return false;
        }
    }

    private Integer resolveViaProtocol(Player player) {
        try {
            Class<?> viaClass = Class.forName("com.viaversion.viaversion.api.Via");
            Object api = viaClass.getMethod("getAPI").invoke(null);
            Object res = api.getClass().getMethod("getPlayerVersion", UUID.class).invoke(api, player.getUniqueId());
            return res instanceof Integer i ? i : null;
        } catch (Exception ignored) {
            return null;
        }
    }
}
