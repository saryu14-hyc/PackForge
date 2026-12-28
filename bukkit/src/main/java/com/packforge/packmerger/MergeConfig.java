package com.packforge.packmerger;

import java.nio.file.Path;
import java.util.List;

/**
 * Configuration snapshot for a single {@link PackMergerEngine} build run.
 */
public record MergeConfig(
        int packFormat,
        int supportedMinFormat,
        int supportedMaxFormat,
        String description,
        List<String> priorityOrder,
        List<Path> externalSources,
        List<String> excludeGlobs,
        boolean mergeAdditiveAssets,
        boolean mergeItemModels,
        boolean generateModernItemDefinitions,
        boolean autoAtlasDirectories,
        boolean warnConflicts,
        boolean auditMissingTextures,
        boolean minifyJson,
        boolean stripJsonComments,
        boolean optimizePng,
        boolean skipFontResize,
        int maxTextureSize,
        int maxAnimatedFrameWidth,
        int zipCompressionLevel,
        Path outputZipPath,
        boolean writeSha1,
        Path mirrorExportDir
) {
    /**
     * Default file globs excluded from merged resource packs (editor projects, OS junk, archives).
     */
    public static List<String> defaultExcludes() {
        return List.of(
                "**/*.bbmodel",
                "**/*.psd",
                "**/*.md",
                "**/*.db",
                "**/*.ini",
                "**/.DS_Store",
                "**/Thumbs.db",
                "**/__MACOSX/**",
                "**/*.zip",
                "**/*.gz"
        );
    }
}
