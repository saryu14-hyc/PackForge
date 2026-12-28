package com.packforge.engine.command;

import com.packforge.engine.PackForgeBootstrap;
import com.packforge.engine.config.PackForgeConfig;
import com.packforge.packmerger.MergeReport;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Unified {@code /packforge} / {@code /pf} / {@code /packmerger} command registered on Bukkit's CommandMap.
 */
public final class PackForgeCommand extends Command {

    private final PackForgeBootstrap bootstrap;

    public PackForgeCommand(PackForgeBootstrap bootstrap) {
        super(
                "packforge",
                "PackForge pack merger, optimizer & Bedrock custom item exporter",
                "/pf <build|reload|report|send|bedrock>",
                List.of("pf", "packmerger")
        );
        setPermission("packforge.admin");
        this.bootstrap = bootstrap;
    }

    @Override
    public boolean execute(@NotNull CommandSender sender, @NotNull String label, @NotNull String[] args) {
        if (!sender.hasPermission("packforge.admin")) {
            msg(sender, "<red>You do not have permission.</red>");
            return true;
        }
        String sub = args.length > 0 ? args[0].toLowerCase(Locale.ROOT) : "help";
        switch (sub) {
            case "build" -> {
                msg(sender, "<gold>[PackForge] Starting pack merge & optimization...</gold>");
                this.bootstrap.mergeService().rebuildAsync((report, err) -> {
                    if (err != null) {
                        msg(sender, "<red>[PackForge] Build failed: " + err.getMessage() + "</red>");
                    } else if (report != null) {
                        sendReport(sender, report);
                    }
                });
            }
            case "reload" -> {
                this.bootstrap.reload();
                msg(sender, "<green>[PackForge] Merger & engine rules reloaded. Run /" + label + " build to rebuild the pack ZIP.</green>");
            }
            case "report" -> {
                MergeReport last = this.bootstrap.mergeService().lastReport();
                if (last == null) {
                    msg(sender, "<yellow>[PackForge] No pack build report available yet.</yellow>");
                } else {
                    sendReport(sender, last);
                }
            }
            case "send" -> {
                String target = args.length > 1 ? args[1] : "all";
                int count = this.bootstrap.mergeService().dispatchToTarget(target);
                msg(sender, "<green>[PackForge] Resource pack sent to " + count + " player(s).</green>");
            }
            case "bedrock" -> {
                msg(sender, "<gold>[PackForge] Exporting Bedrock mappings & .mcpack...</gold>");
                this.bootstrap.exportBedrockAsync((res, err) -> {
                    if (err != null) {
                        msg(sender, "<red>[PackForge] Bedrock export failed: " + err.getMessage() + "</red>");
                    } else if (res != null) {
                        msg(sender, "<green>[PackForge] Bedrock ready: " + res.mappedItems()
                                + " items, " + res.copiedTextures() + " textures -> "
                                + res.mcpackPath().getFileName() + "</green>");
                    }
                });
            }
            default -> msg(sender, "<yellow>Usage: /" + label + " <build|reload|report|send [player|all]|bedrock></yellow>");
        }
        return true;
    }

    @Override
    public @NotNull List<String> tabComplete(@NotNull CommandSender sender, @NotNull String alias, @NotNull String[] args) {
        if (!sender.hasPermission("packforge.admin")) return List.of();
        if (args.length == 1) {
            List<String> subs = List.of("build", "reload", "report", "send", "bedrock");
            List<String> out = new ArrayList<>();
            for (String s : subs) {
                if (s.startsWith(args[0].toLowerCase(Locale.ROOT))) out.add(s);
            }
            return out;
        }
        if (args.length == 2 && "send".equalsIgnoreCase(args[0])) {
            List<String> out = new ArrayList<>();
            if ("all".startsWith(args[1].toLowerCase(Locale.ROOT))) out.add("all");
            for (var p : Bukkit.getOnlinePlayers()) {
                if (p.getName().toLowerCase(Locale.ROOT).startsWith(args[1].toLowerCase(Locale.ROOT))) {
                    out.add(p.getName());
                }
            }
            return out;
        }
        return List.of();
    }

    private static void sendReport(CommandSender sender, MergeReport r) {
        String zipMb = String.format("%.2f", r.zipBytes() / 1048576.0);
        String rawBeforeMb = String.format("%.2f", r.rawBytesBefore() / 1048576.0);
        String rawAfterMb = String.format("%.2f", r.rawBytesAfter() / 1048576.0);
        msg(sender, "<aqua>=== PackForge Report (" + r.durationMs() + " ms) ===</aqua>");
        msg(sender, "<gray>Layers (" + r.sourceLayers().size() + "): " + String.join(" -> ", r.sourceLayers()) + "</gray>");
        msg(sender, "<green>Files: " + r.totalEntries() + " | Raw: " + rawBeforeMb + " MB -> " + rawAfterMb + " MB | ZIP: " + zipMb + " MB</green>");
        msg(sender, "<white>SHA-1: " + r.sha1Hex() + "</white>");
        msg(sender, "<yellow>PNG resized: " + r.resizedPngs().size() + " | CMD conflicts: " + r.cmdConflicts().size() + " | Missing textures: " + r.missingTextures().size() + "</yellow>");
        r.cmdConflicts().stream().limit(5).forEach(c -> msg(sender, "<gold>  [Conflict] " + c + "</gold>"));
        r.missingTextures().stream().limit(5).forEach(m -> msg(sender, "<red>  [Missing] " + m + "</red>"));
    }

    private static void msg(CommandSender sender, String miniMessage) {
        sender.sendMessage(PackForgeConfig.legacyHex(null, miniMessage));
    }
}
