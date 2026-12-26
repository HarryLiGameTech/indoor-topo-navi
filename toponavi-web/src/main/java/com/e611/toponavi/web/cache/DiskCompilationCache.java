package com.e611.toponavi.web.cache;

import compiler.CompilationResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/** Best-effort storage of serialized compilation results and their optional hash sidecars. */
@Service
public final class DiskCompilationCache implements CompilationCache {
    private static final Logger LOG = LoggerFactory.getLogger(DiskCompilationCache.class);
    private final Path directory;

    public DiskCompilationCache() {
        this(Path.of(System.getProperty("user.home"), ".toponavi-cache"));
    }

    public DiskCompilationCache(Path directory) {
        this.directory = directory;
        try {
            Files.createDirectories(directory);
        } catch (IOException error) {
            LOG.warn("Could not create compilation cache directory {}", directory, error);
        }
    }

    @Override
    public CompilationResult getOrCompile(String buildingId, Map<String, String> files, Map<String, Object> params,
                                          Supplier<CompilationResult> compiler) {
        var key = CompilationCacheKey.of(buildingId, files, params);
        return load(key).orElseGet(() -> {
            CompilationResult result = compiler.get();
            save(key, result);
            return result;
        });
    }

    private Optional<CompilationResult> load(CompilationCacheKey key) {
        Path file = directory.resolve(key.hash() + ".ser");
        if (!Files.exists(file)) return Optional.empty();

        Path meta = directory.resolve(key.hash() + ".meta");
        try {
            if (Files.exists(meta) && !key.hash().equals(Files.readString(meta).trim())) {
                Files.deleteIfExists(file);
                return Optional.empty();
            }
            try (var input = new ObjectInputStream(Files.newInputStream(file))) {
                return Optional.of((CompilationResult) input.readObject());
            }
        } catch (IOException | ClassNotFoundException error) {
            LOG.warn("Could not read compilation cache entry {}", key.hash(), error);
            return Optional.empty();
        }
    }

    private void save(CompilationCacheKey key, CompilationResult result) {
        Path temporary = null;
        try {
            temporary = Files.createTempFile(directory, key.hash(), ".tmp");
            try (var output = new ObjectOutputStream(Files.newOutputStream(temporary))) {
                output.writeObject(result);
            }
            Files.move(temporary, directory.resolve(key.hash() + ".ser"),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            Files.writeString(directory.resolve(key.hash() + ".meta"), key.hash());
        } catch (IOException error) {
            LOG.warn("Could not write compilation cache entry {}", key.hash(), error);
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException error) {
                    LOG.warn("Could not remove temporary compilation file {}", temporary, error);
                }
            }
        }
    }
}
