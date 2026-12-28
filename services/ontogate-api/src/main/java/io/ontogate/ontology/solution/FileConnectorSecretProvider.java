// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import io.ontogate.ontology.security.AccessDeniedException;

/** Reads connector secrets from individual files such as Docker secrets mounts. */
@Component
public class FileConnectorSecretProvider implements SecretProvider {
    private static final Pattern SAFE_KEY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,255}");
    private static final long MAX_SECRET_BYTES = 65_536;
    private final Path directory;

    public FileConnectorSecretProvider(
        @Value("${ontology.platform.security.secret-file-directory:/run/secrets/ontology-connectors}") String directory
    ) {
        this.directory = Path.of(directory).toAbsolutePath().normalize();
    }

    @Override public String providerName() { return "FILE"; }

    @Override public boolean isConfigured(String key) {
        Path path = safePath(key);
        return path != null && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
            && Files.isReadable(path) && sizeWithinLimit(path);
    }

    @Override public String resolve(String key) {
        Path path = safePath(key);
        if (path == null || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(path)) {
            throw missing(key);
        }
        try {
            long size = Files.size(path);
            if (size < 1 || size > MAX_SECRET_BYTES) throw missing(key);
            String value = Files.readString(path, StandardCharsets.UTF_8).replaceFirst("[\\r\\n]+$", "");
            if (value.isEmpty() || value.indexOf('\0') >= 0) throw missing(key);
            return value;
        } catch (IOException unreadable) {
            throw missing(key);
        }
    }

    private Path safePath(String key) {
        if (key == null || !SAFE_KEY.matcher(key.trim()).matches()) return null;
        Path path = directory.resolve(key.trim()).normalize();
        return path.getParent() != null && path.getParent().equals(directory) ? path : null;
    }

    private static boolean sizeWithinLimit(Path path) {
        try { long size = Files.size(path); return size > 0 && size <= MAX_SECRET_BYTES; }
        catch (IOException unreadable) { return false; }
    }

    private static AccessDeniedException missing(String key) {
        return new AccessDeniedException(422, "File credential reference is not configured or readable: " + String.valueOf(key));
    }
}
