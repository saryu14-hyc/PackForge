package com.packforge.engine;

import com.packforge.engine.bedrock.BedrockPackExporter;
import com.packforge.engine.command.PackForgeCommand;
import com.packforge.engine.config.PackForgeConfig;
import com.packforge.engine.item.ConditionalItemEnhancer;
import com.packforge.engine.perf.EntityVisibilityTask;
import com.packforge.engine.recipe.CustomRecipeEnhancer;
import com.packforge.packmerger.MergeReport;
import com.packforge.packmerger.PackMergeService;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;

/**
 * Unified PackForge subsystem orchestrator:
 * manages embedded pack merging, legacy 1.20.4 Bedrock export, conditional/interactive items,
 * custom recipe preview/actions, and Paper entity visibility culling.
 */
public final class PackForgeBootstrap {

    private final JavaPlugin plugin;
    private final PackMergeService mergeService;
    private final ConditionalItemEnhancer itemEnhancer;
    private final CustomRecipeEnhancer recipeEnhancer;
    private final EntityVisibilityTask entityVisibilityTask;
    private final BedrockPackExporter bedrockExporter = new BedrockPackExporter();

    private volatile YamlConfiguration engineConfig;
    private volatile boolean bedrockLegacyEnabled = true;
    private volatile boolean bedrockAutoOnMerge = true;

    public PackForgeBootstrap(JavaPlugin plugin) {
        this.plugin = plugin;
        this.mergeService = new PackMergeService(plugin);
        this.itemEnhancer = new ConditionalItemEnhancer(plugin);
        this.recipeEnhancer = new CustomRecipeEnhancer();
        this.entityVisibilityTask = new EntityVisibilityTask(plugin);
    }

    public PackMergeService mergeService() {
        return this.mergeService;
    }

    public void enable() {
        reload();
        var pm = Bukkit.getPluginManager();
        pm.registerEvents(this.itemEnhancer, this.plugin);
        pm.registerEvents(this.recipeEnhancer, this.plugin);

        this.mergeService.setPostBuildHook(this::onMergedPackReady);
        this.mergeService.start();

        registerCommand();
        this.plugin.getLogger().info("[PackForge] Subsystems active: Merger, BedrockLegacy, ItemEnhancer, RecipeEnhancer, EntityVisibility.");
    }

    public void reload() {
        YamlConfiguration cfg = PackForgeConfig.loadOrCopyDefault(this.plugin, "packforge_engine.yml");
        this.engineConfig = cfg;
        this.bedrockLegacyEnabled = cfg.getBoolean("bedrock-legacy.enabled", true);
        this.bedrockAutoOnMerge = cfg.getBoolean("bedrock-legacy.auto-export-on-merge", true);

        this.mergeService.reloadConfiguration();
        this.itemEnhancer.reload(cfg);
        this.recipeEnhancer.reload(cfg);
        this.entityVisibilityTask.reloadAndStart(cfg);
    }

    public void disable() {
        this.entityVisibilityTask.stop();
        this.mergeService.stop();
    }

    public void triggerAutoMergeFromCraftEngine() {
        if (!this.mergeService.isEnabled()) return;
        Bukkit.getScheduler().runTaskLater(this.plugin, () ->
                this.mergeService.rebuildAsync((report, err) -> {
                    if (err != null) {
                        this.plugin.getLogger().warning("[PackForge Merger] Auto-merge after generation failed: " + err.getMessage());
                    } else if (report != null && report.totalEntries() > 0) {
                        int sent = this.mergeService.dispatchToTarget("all");
                        this.plugin.getLogger().info(String.format(
                                "[PackForge Merger] Merged CraftEngine pack (%d files, %.2f MB, sent=%d)",
                                report.totalEntries(), report.zipBytes() / 1048576.0, sent
                        ));
                    }
                }), 20L);
    }

    public void exportBedrockAsync(BiConsumer<BedrockPackExporter.ExportResult, Throwable> callback) {
        CompletableFuture.supplyAsync(() -> {
            try {
                Path source = resolveBedrockInputSource();
                return exportBedrock(source, null);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }).whenComplete((result, error) -> {
            Throwable unwrapped = error != null && error.getCause() != null ? error.getCause() : error;
            Runnable deliver = () -> {
                if (callback != null) callback.accept(result, unwrapped);
            };
            if (Bukkit.isPrimaryThread()) deliver.run();
            else Bukkit.getScheduler().runTask(this.plugin, deliver);
        });
    }

    public BedrockPackExporter.ExportResult exportBedrock(Path sourcePath, Path customOutputDir) throws IOException {
        YamlConfiguration cfg = this.engineConfig != null
                ? this.engineConfig
                : PackForgeConfig.loadOrCopyDefault(this.plugin, "packforge_engine.yml");
        Path dataDir = this.plugin.getDataFolder().toPath();
        Path outDir = customOutputDir != null
                ? customOutputDir
                : resolvePath(dataDir, cfg.getString("bedrock-legacy.output-dir", "bedrock"));
        String packName = cfg.getString("bedrock-legacy.pack-name", "PackForge Bedrock Custom");
        String packDesc = cfg.getString("bedrock-legacy.pack-description", "PackForge Auto-Generated Bedrock Custom Items");
        Path mappingsMirror = optionalPath(dataDir, cfg.getString("bedrock-legacy.geyser-mappings-mirror", ""));
        Path packsMirror = optionalPath(dataDir, cfg.getString("bedrock-legacy.geyser-packs-mirror", ""));
        return this.bedrockExporter.export(sourcePath, outDir, packName, packDesc, mappingsMirror, packsMirror);
    }

    private void onMergedPackReady(Path mergedZip, MergeReport report) {
        if (!this.bedrockLegacyEnabled || !this.bedrockAutoOnMerge || mergedZip == null || !Files.isRegularFile(mergedZip)) {
            return;
        }
        CompletableFuture.runAsync(() -> {
            try {
                BedrockPackExporter.ExportResult res = exportBedrock(mergedZip, null);
                this.plugin.getLogger().info("[PackForge Bedrock] Exported " + res.mappedItems() + " custom mappings + "
                        + res.copiedTextures() + " textures -> " + res.mcpackPath().getFileName());
            } catch (Exception e) {
                this.plugin.getLogger().warning("[PackForge Bedrock] Auto-export failed: " + e.getMessage());
            }
        });
    }

    private Path resolveBedrockInputSource() throws IOException {
        Path mergedZip = this.mergeService.currentOutputZip();
        if (mergedZip != null && Files.isRegularFile(mergedZip)) return mergedZip;

        Path dataDir = this.plugin.getDataFolder().toPath();
        Path ceZip = dataDir.resolve("generated/resource_pack.zip");
        if (Files.isRegularFile(ceZip)) return ceZip;

        Path ceDir = dataDir.resolve("generated");
        if (Files.isDirectory(ceDir)) return ceDir;

        throw new IOException("No source resource pack (.zip or generated/) found for Bedrock export.");
    }

    private void registerCommand() {
        try {
            Bukkit.getCommandMap().register("packforge", new PackForgeCommand(this));
        } catch (Throwable t) {
            this.plugin.getLogger().warning("[PackForge] Failed registering /pf command: " + t.getMessage());
        }
    }

    private static Path resolvePath(Path base, String raw) {
        Path p = Path.of(raw);
        return p.isAbsolute() ? p : base.resolve(p).normalize();
    }

    private static Path optionalPath(Path base, String raw) {
        if (raw == null || raw.isBlank()) return null;
        return resolvePath(base, raw.trim());
    }
}
