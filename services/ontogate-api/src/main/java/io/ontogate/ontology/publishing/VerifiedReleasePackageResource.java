// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.publishing;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

import org.springframework.core.io.AbstractResource;

final class VerifiedReleasePackageResource extends AbstractResource {
    private final Path path;
    private final long expectedSize;
    private final String expectedSha256;

    VerifiedReleasePackageResource(Path path, long expectedSize, String expectedSha256) {
        this.path = path;
        this.expectedSize = expectedSize;
        this.expectedSha256 = expectedSha256;
    }

    @Override
    public String getDescription() {
        return "verified ontology release package";
    }

    @Override
    public String getFilename() {
        return path.getFileName().toString();
    }

    @Override
    public long contentLength() {
        return expectedSize;
    }

    @Override
    public InputStream getInputStream() throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) != expectedSize) {
            throw new IOException("Release package changed after integrity verification");
        }
        InputStream source = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
        try {
            return new VerifyingInputStream(source, expectedSize, expectedSha256);
        } catch (RuntimeException error) {
            source.close();
            throw error;
        }
    }

    private static final class VerifyingInputStream extends FilterInputStream {
        private final MessageDigest digest;
        private final long expectedSize;
        private final String expectedSha256;
        private long count;
        private boolean verified;

        private VerifyingInputStream(InputStream source, long expectedSize, String expectedSha256) {
            super(source);
            this.expectedSize = expectedSize;
            this.expectedSha256 = expectedSha256;
            try {
                this.digest = MessageDigest.getInstance("SHA-256");
            } catch (Exception error) {
                throw new IllegalStateException("SHA-256 unavailable", error);
            }
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value < 0) {
                verify();
            } else {
                digest.update((byte) value);
                count++;
            }
            return value;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            int read = super.read(bytes, offset, length);
            if (read < 0) {
                verify();
            } else {
                digest.update(bytes, offset, read);
                count += read;
            }
            return read;
        }

        private void verify() throws IOException {
            if (verified) return;
            verified = true;
            String actualSha256 = HexFormat.of().formatHex(digest.digest());
            if (count != expectedSize || !actualSha256.equals(expectedSha256)) {
                throw new IOException("Release package changed while it was being streamed");
            }
        }
    }
}
