package com.e611.toponavi.web.cache;

import compiler.CompilationResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InvalidObjectException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/** Best-effort storage of serialized compilation results and their optional hash sidecars. */
public final class DiskCompilationCache implements CompilationCache {
    private static final Logger LOG = LoggerFactory.getLogger(DiskCompilationCache.class);
    private final Path directory;
    private final CompilationCacheMetrics metrics;

    public DiskCompilationCache() {
        this(new CompilationCacheMetrics());
    }

    DiskCompilationCache(CompilationCacheMetrics metrics) {
        this(Path.of(System.getProperty("user.home"), ".toponavi-cache"), metrics);
    }

    public DiskCompilationCache(Path directory) {
        this(directory, new CompilationCacheMetrics());
    }

    private DiskCompilationCache(Path directory, CompilationCacheMetrics metrics) {
        this.directory = directory;
        this.metrics = metrics;
        try {
            Files.createDirectories(directory);
        } catch (IOException | SecurityException error) {
            LOG.warn("Could not create compilation cache directory {}", directory, error);
        }
    }

    @Override
    public CompilationResult getOrCompile(String buildingId, Map<String, String> files, Map<String, Object> params,
                                          Supplier<CompilationResult> compiler) {
        if (metrics.reportDue(System.nanoTime())) metrics.reportDisk();
        return getOrCompile(CompilationCacheKey.of(buildingId, files, params), compiler);
    }

    CompilationResult getOrCompile(CompilationCacheKey key, Supplier<CompilationResult> compiler) {
        var cached = load(key);
        if (cached.isPresent()) {
            metrics.diskHits.increment();
            return cached.get();
        }
        metrics.diskMisses.increment();
        CompilationResult result = compiler.get();
        save(key, result);
        return result;
    }

    private Optional<CompilationResult> load(CompilationCacheKey key) {
        Path file = directory.resolve(key.hash() + ".ser");
        Path meta = directory.resolve(key.hash() + ".meta");
        try {
            if (!Files.exists(file)) return Optional.empty();
            if (Files.exists(meta) && !key.hash().equals(Files.readString(meta).trim())) {
                Files.deleteIfExists(file);
                return Optional.empty();
            }
            try (var stream = new BufferedInputStream(Files.newInputStream(file));
                 var input = new ObjectInputStream(stream)) {
                if (input.readObject() instanceof CompilationResult result) return Optional.of(result);
                throw new InvalidObjectException("Expected a CompilationResult");
            }
        } catch (IOException | ClassNotFoundException | RuntimeException error) {
            LOG.warn("Could not read compilation cache entry {}", key.hash(), error);
            return Optional.empty();
        }
    }

    private void save(CompilationCacheKey key, CompilationResult result) {
        Path temporary = null;
        try {
            temporary = Files.createTempFile(directory, key.hash(), ".tmp");
            try (var stream = new BufferedOutputStream(Files.newOutputStream(temporary));
                 var output = new ObjectOutputStream(stream)) {
                output.writeObject(result);
            }
            Files.move(temporary, directory.resolve(key.hash() + ".ser"),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            Files.writeString(directory.resolve(key.hash() + ".meta"), key.hash());
        } catch (IOException | RuntimeException error) {
            metrics.diskWriteFailures.increment();
            LOG.warn("Could not write compilation cache entry {}", key.hash(), error);
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException | SecurityException error) {
                    LOG.warn("Could not remove temporary compilation file {}", temporary, error);
                }
            }
        }
    }
}
