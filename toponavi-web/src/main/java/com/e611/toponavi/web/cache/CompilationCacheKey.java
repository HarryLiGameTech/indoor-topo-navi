package com.e611.toponavi.web.cache;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/** The v3 digest identifies the snapshot. Count the input bytes while hashing to avoid encoding them again. */
record CompilationCacheKey(String hash, long inputBytes) {
    // Change when the serialized CompilationResult or a nested type changes shape.
    private static final String CACHE_FORMAT = "compilation-v3";

    static CompilationCacheKey of(String buildingId, Map<String, String> files, Map<String, Object> params) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 algorithm not available", error);
        }

        part(digest, CACHE_FORMAT);
        part(digest, buildingId);
        long inputBytes = 0;
        for (var file : files.entrySet().stream().sorted(Map.Entry.comparingByKey()).toList()) {
            part(digest, file.getKey());
            if (file.getValue() != null) inputBytes += part(digest, file.getValue());
        }
        if (params != null) {
            for (var param : params.entrySet().stream().sorted(Map.Entry.comparingByKey()).toList()) {
                part(digest, param.getKey());
                part(digest, param.getValue().getClass().getName());
                inputBytes += part(digest, String.valueOf(param.getValue()));
            }
        }
        return new CompilationCacheKey(HexFormat.of().formatHex(digest.digest()), inputBytes);
    }

    // v3 prefixes each UTF-8 byte sequence with a four-byte big-endian length.
    private static int part(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
        return bytes.length;
    }
}
