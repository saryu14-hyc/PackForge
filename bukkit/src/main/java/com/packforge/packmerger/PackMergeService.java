package com.packforge.packmerger;

import com.packforge.engine.config.PackForgeConfig;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

/**
 * Coordinates embedded pack merging, HTTP self-hosting, and resource-pack dispatch inside PackForge.
 */
public final class PackMergeService {

    private static final List<Map.Entry<String, List<String>>> EXTERNAL_PLUGIN_PACKS = List.of(
            Map.entry("ModelEngine", List.of("resource pack.zip", "resource pack")),
            Map.entry("BetterHUD", List.of("build")),
            Map.entry("MythicCrucible", List.of("pack")),
            Map.entry("QualityArmory", List.of("resourcepack.zip", "resourcepack")),
            Map.entry("MTVehicles", List.of("resourcepack.zip", "resourcepack"))
    );

    private final Plugin plugin;
    private final PackMergerEngine engine = new PackMergerEngine();
    private final AtomicBoolean building = new AtomicBoolean(false);
    private final SelfHostServer selfHost;
    private final PackDispatcher dispatcher;

    private volatile boolean enabled = true;
    private volatile MergeReport lastReport;
    private volatile MergeConfig mergeConfig;
    private volatile YamlConfiguration rawConfig;
    private volatile PackDispatcher.DispatchState dispatchState;
    private volatile BiConsumer<Path, MergeReport> postBuildHook;

    public PackMergeService(Plugin plugin) {
        this.plugin = plugin;
        this.selfHost = new SelfHostServer(plugin.getLogger());
        reloadConfiguration();
        this.dispatcher = new PackDispatcher(plugin, () -> this.dispatchState);
    }

    public PackDispatcher dispatcher() {
        return this.dispatcher;
    }

    public MergeReport lastReport() {
        return this.lastReport;
    }

    public boolean isEnabled() {
        return this.enabled;
    }

    public Path currentOutputZip() {
        MergeConfig cfg = this.mergeConfig;
        return cfg != null ? cfg.outputZipPath() : null;
    }

    public void setPostBuildHook(BiConsumer<Path, MergeReport> postBuildHook) {
        this.postBuildHook = postBuildHook;
    }

    public void start() {
        Bukkit.getPluginManager().registerEvents(this.dispatcher, this.plugin);
        if (!this.enabled) return;

        rebuildAsync((report, err) -> {
            if (err != null) {
                this.plugin.getLogger().warning("[PackForge Merger] Auto-build failed: " + err.getMessage());
            } else if (report != null && !report.sourceLayers().isEmpty()) {
                this.plugin.getLogger().info(String.format(
                        "[PackForge Merger] Pack ready (%d files, %.2f MB, SHA1=%s)",
                        report.totalEntries(), report.zipBytes() / 1048576.0, report.sha1Hex()
                ));
            }
        });
    }

    public void stop() {
        this.selfHost.stop();
    }

    public synchronized void reloadConfiguration() {
        YamlConfiguration cfg = PackForgeConfig.loadOrCopyDefault(this.plugin, "packforge_merger.yml");
        this.rawConfig = cfg;
        this.enabled = cfg.getBoolean("enabled", true);

        Path basePath = this.plugin.getDataFolder().toPath();
        try {
            Files.createDirectories(basePath.resolve("packs"));
        } catch (Exception ignored) {
            // Best-effort folder creation.
        }

        String rawOutPath = cfg.getString("output.zip-path", "output/packforge-merged.zip");
        Path zipPath = resolvePath(basePath, rawOutPath);
        String mirrorRaw = cfg.getString("output.mirror-export-dir", "").trim();
        Path mirrorDir = mirrorRaw.isEmpty() ? null : resolvePath(basePath, mirrorRaw);

        List<Integer> formats = cfg.getIntegerList("pack.supported-formats");
        int minFmt = formats.size() > 0 ? formats.get(0) : 15;
        int maxFmt = formats.size() > 1 ? formats.get(1) : 84;

        List<String> excludes = cfg.getStringList("pack.exclude-globs");
        if (excludes.isEmpty()) {
            excludes = MergeConfig.defaultExcludes();
        }

        Set<Path> externalPaths = new LinkedHashSet<>();
        Path ceGeneratedZip = basePath.resolve("generated/resource_pack.zip").normalize();
        Path ceGeneratedDir = basePath.resolve("generated").normalize();
        if (Files.isRegularFile(ceGeneratedZip)) {
            externalPaths.add(ceGeneratedZip);
        } else if (Files.isDirectory(ceGeneratedDir)) {
            externalPaths.add(ceGeneratedDir);
        }

        for (String raw : cfg.getStringList("pack.external-sources")) {
            if (raw != null && !raw.isBlank()) {
                externalPaths.add(resolvePath(basePath, raw.trim()));
            }
        }
        if (cfg.getBoolean("pack.auto-detect-plugins", true)) {
            detectExternalPluginPacks(externalPaths);
        }

        this.mergeConfig = new MergeConfig(
                cfg.getInt("pack.format", 22),
                minFmt,
                maxFmt,
                cfg.getString("pack.description", "PackForge Merged Pack"),
                cfg.getStringList("pack.priority-order"),
                new ArrayList<>(externalPaths),
                excludes,
                cfg.getBoolean("merge.additive-assets", true),
                cfg.getBoolean("merge.item-models", true),
                cfg.getBoolean("merge.generate-modern-items", true),
                cfg.getBoolean("merge.auto-atlas-directories", true),
                cfg.getBoolean("merge.warn-conflicts", true),
                cfg.getBoolean("merge.audit-missing-textures", true),
                cfg.getBoolean("optimize.minify-json", true),
                cfg.getBoolean("optimize.strip-json-comments", true),
                cfg.getBoolean("optimize.optimize-png", true),
                cfg.getBoolean("optimize.skip-font-resize", true),
                cfg.getInt("optimize.max-texture-size", 128),
                cfg.getInt("optimize.max-animated-frame-width", 64),
                cfg.getInt("optimize.zip-compression-level", 9),
                zipPath,
                cfg.getBoolean("output.write-sha1", true),
                mirrorDir
        );

        boolean selfHostEnabled = cfg.getBoolean("output.self-host.enabled", false);
        String configuredUrl = cfg.getString("dispatch.public-url", "").trim();
        String effectiveUrl = !configuredUrl.isEmpty()
                ? configuredUrl
                : (selfHostEnabled ? cfg.getString("output.self-host.public-url", "").trim() : "");

        Set<String> excludedPlayers = cfg.getStringList("dispatch.excluded-players").stream()
                .map(s -> s == null ? "" : s.trim().toLowerCase(Locale.ROOT))
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());

        String currentSha = this.lastReport != null ? this.lastReport.sha1Hex() : "";
        this.dispatchState = new PackDispatcher.DispatchState(
                cfg.getBoolean("dispatch.send-on-join", false),
                effectiveUrl,
                currentSha,
                cfg.getLong("dispatch.delay-ticks", 10L),
                cfg.getBoolean("dispatch.required", false),
                cfg.getBoolean("dispatch.clear-previous-packs", false),
                cfg.getBoolean("dispatch.kick-on-decline", false),
                cfg.getString("dispatch.kick-message", "<red>Resource pack is required to play on this server.</red>"),
                cfg.getString("dispatch.prompt", "<gold>Downloading server resource pack...</gold>"),
                cfg.getBoolean("dispatch.skip-bedrock", true),
                Set.copyOf(cfg.getStringList("dispatch.excluded-versions")),
                excludedPlayers
        );
    }

    public void rebuildAsync(BiConsumer<MergeReport, Throwable> callback) {
        if (!this.enabled) {
            if (callback != null) {
                callback.accept(null, new IllegalStateException("PackForge merger is disabled in packforge_merger.yml."));
            }
            return;
        }
        if (!this.building.compareAndSet(false, true)) {
            if (callback != null) {
                callback.accept(null, new IllegalStateException("A pack build is already running."));
            }
            return;
        }

        reloadConfiguration();
        Path packsDir = this.plugin.getDataFolder().toPath().resolve("packs");
        MergeConfig cfgSnapshot = this.mergeConfig;
        YamlConfiguration yml = this.rawConfig;
        boolean selfHostEnabled = yml != null && yml.getBoolean("output.self-host.enabled", false);
        String bindHost = yml != null ? yml.getString("output.self-host.bind-host", "0.0.0.0") : "0.0.0.0";
        int port = yml != null ? yml.getInt("output.self-host.port", 8085) : 8085;

        CompletableFuture.supplyAsync(() -> {
            try {
                MergeReport report = this.engine.build(packsDir, cfgSnapshot);
                if (selfHostEnabled && report.totalEntries() > 0) {
                    this.selfHost.publish(bindHost, port, cfgSnapshot.outputZipPath(), report.sha1Hex());
                }
                return report;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }).whenComplete((report, error) -> {
            this.building.set(false);
            Throwable unwrapped = error != null && error.getCause() != null ? error.getCause() : error;
            Runnable finishTask = () -> {
                if (report != null) {
                    this.lastReport = report;
                    if (this.dispatchState != null) {
                        this.dispatchState = this.dispatchState.withSha1(report.sha1Hex());
                    }
                    if (!report.cmdConflicts().isEmpty()) {
                        this.plugin.getLogger().warning("[PackForge Merger] CustomModelData conflicts: " + report.cmdConflicts().size());
                        report.cmdConflicts().stream().limit(10).forEach(c -> this.plugin.getLogger().warning("  - " + c));
                    }
                    if (!report.missingTextures().isEmpty()) {
                        this.plugin.getLogger().warning("[PackForge Merger] Missing textures: " + report.missingTextures().size());
                        report.missingTextures().stream().limit(10).forEach(m -> this.plugin.getLogger().warning("  - " + m));
                    }
                    BiConsumer<Path, MergeReport> hook = this.postBuildHook;
                    if (hook != null && report.totalEntries() > 0) {
                        hook.accept(cfgSnapshot.outputZipPath(), report);
                    }
                }
                if (callback != null) {
                    callback.accept(report, unwrapped);
                }
            };
            if (Bukkit.isPrimaryThread()) {
                finishTask.run();
            } else {
                Bukkit.getScheduler().runTask(this.plugin, finishTask);
            }
        });
    }

    public int dispatchToTarget(String target) {
        PackDispatcher.DispatchState state = this.dispatchState;
        if (state == null || state.publicUrl().isBlank()) return 0;
        if ("all".equalsIgnoreCase(target)) {
            int count = 0;
            for (var player : Bukkit.getOnlinePlayers()) {
                if (this.dispatcher.shouldSendTo(player, state) && this.dispatcher.sendToPlayer(player, state)) {
                    count++;
                }
            }
            return count;
        }
        var player = Bukkit.getPlayerExact(target);
        if (player == null) return 0;
        return this.dispatcher.sendToPlayer(player, state) ? 1 : 0;
    }

    private Path resolvePath(Path base, String raw) {
        Path p = Path.of(raw);
        return p.isAbsolute() ? p : base.resolve(p).normalize();
    }

    private void detectExternalPluginPacks(Set<Path> out) {
        for (Map.Entry<String, List<String>> candidate : EXTERNAL_PLUGIN_PACKS) {
            Plugin pl = Bukkit.getPluginManager().getPlugin(candidate.getKey());
            if (pl == null || !pl.isEnabled()) continue;
            Path root = pl.getDataFolder().toPath();
            for (String sub : candidate.getValue()) {
                Path target = root.resolve(sub).normalize();
                if (Files.exists(target)) {
                    out.add(target);
                    break;
                }
            }
        }
    }
}
