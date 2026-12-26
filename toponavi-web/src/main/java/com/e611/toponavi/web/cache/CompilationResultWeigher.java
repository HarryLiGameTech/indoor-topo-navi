package com.e611.toponavi.web.cache;

import compiler.CompilationResult;

/** Conservative, static KiB estimates calibrated against compiled maps. Run only on a cache miss. */
final class CompilationResultWeigher {
    private static final int MIN_KIB = 64;
    private static final long MAX_BYTES = 1024L * Integer.MAX_VALUE;

    private CompilationResultWeigher() {}

    static int estimateKiB(CompilationResult result, long inputBytes) {
        // Source-heavy maps retain strings and metadata. Templates and dense transport graphs can
        // expand far beyond the source size, so also charge for the resulting graph structure.
        if (inputBytes >= MAX_BYTES / 12) return Integer.MAX_VALUE;
        var transport = result.transportGraph();
        long bytes = 1024L * result.graphs().size() + 1024L * transport.nodes().size();
        for (var graphs = result.graphs().valuesIterator(); graphs.hasNext(); ) {
            var graph = graphs.next();
            bytes += 256L * graph.nodes().size() + 256L * graph.adjacencyList().size();
            if (bytes >= MAX_BYTES) return Integer.MAX_VALUE;
        }
        for (var rows = transport.adjacencyList().valuesIterator(); rows.hasNext(); ) {
            bytes += 128L * rows.next().size();
            if (bytes >= MAX_BYTES) return Integer.MAX_VALUE;
        }

        // Account for the corridor position indexes without forcing their lazy initialization.
        var guidance = result.guidanceIndex();
        for (var lines = guidance.linearSegments().iterator(); lines.hasNext(); ) {
            bytes += 512L * lines.next().nodes().size();
            if (bytes >= MAX_BYTES) return Integer.MAX_VALUE;
        }
        bytes += 512L * guidance.turnHints().size() + 512L * result.warnings().size();
        long estimate = Math.max(12 * inputBytes, bytes);
        return (int) Math.max(MIN_KIB, Math.min(Integer.MAX_VALUE, (estimate + 1023) / 1024));
    }
}
