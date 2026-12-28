package com.packforge.packmerger;

import java.util.List;

/**
 * Immutable summary returned after a pack merge, optimization, and ZIP write.
 */
public record MergeReport(
        List<String> sourceLayers,
        int totalEntries,
        long rawBytesBefore,
        long rawBytesAfter,
        long zipBytes,
        String sha1Hex,
        List<String> resizedPngs,
        List<String> cmdConflicts,
        List<String> missingTextures,
        List<String> warnings,
        long durationMs
) {}
