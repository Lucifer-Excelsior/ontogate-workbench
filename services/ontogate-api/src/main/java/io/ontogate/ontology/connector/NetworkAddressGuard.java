// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.connector;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.spi.InetAddressResolver;
import java.net.spi.InetAddressResolver.LookupPolicy;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.ontogate.ontology.security.AccessDeniedException;

/**
 * Shared SSRF and JDBC connection-string security boundary.
 * Blocks loopback, RFC-1918, link-local, multicast, IPv4 0.0.0.0/8, CGNAT 100.64.0.0/10,
 * reserved ranges, IPv6 ULA fc00::/7 (including AWS IPv6 IMDS fd00:ec2::254), IPv4-mapped IPv6,
 * NAT64 (64:ff9b::/96), 6to4 (2002::/16), and Teredo (2001::/32), plus dangerous JDBC parameters.
 */
public final class NetworkAddressGuard {
    private static final Logger LOG = LoggerFactory.getLogger(NetworkAddressGuard.class);
    private static final Set<String> PG_ALLOWED_PARAMS = Set.of(
        "ssl", "sslmode", "currentschema", "connecttimeout", "sockettimeout",
        "applicationname", "readonly", "rewritebatchedinserts", "stringtype",
        "targetservertype", "loginTimeout".toLowerCase(Locale.ROOT)
    );

    private static final Set<String> MYSQL_ALLOWED_PARAMS = Set.of(
        "usessl", "sslmode", "servertimezone", "connecttimeout", "sockettimeout",
        "characterencoding", "useunicode", "usetimezone"
    );

    private static final long PIN_TTL_NANOS = 5_000_000_000L;
    private static final int MAX_PINNED_HOSTS = 2048;
    private static final ConcurrentHashMap<String, PinnedResolution> PINNED_RESOLUTIONS = new ConcurrentHashMap<>();
    private static final ThreadLocal<Integer> PUBLIC_ONLY_DEPTH = ThreadLocal.withInitial(() -> 0);
    private static final AtomicInteger GUARDED_THREAD_SEQ = new AtomicInteger();
    private static volatile InetAddressResolver BUILTIN_RESOLVER;

    private record PinnedResolution(InetAddress[] addresses, long expiresAtNanos) {}

    public interface GuardScope extends AutoCloseable {
        @Override void close();
    }

    static void installBuiltinResolver(InetAddressResolver builtin) {
        BUILTIN_RESOLVER = builtin;
    }

    public static boolean isJvmResolverInstalled() {
        if (BUILTIN_RESOLVER == null) {
            try {
                InetAddress.getByName("localhost");
            } catch (Exception ex) {
                LOG.debug("Localhost resolution probe during resolver check failed: {}", ex.getMessage());
            }
        }
        return BUILTIN_RESOLVER != null;
    }

    public static boolean isPublicOnlyScopeActive() {
        return PUBLIC_ONLY_DEPTH.get() > 0;
    }

    public static GuardScope enterPublicOnlyScope(boolean enforcePublicOnly) {
        if (!enforcePublicOnly) {
            return () -> {};
        }
        PUBLIC_ONLY_DEPTH.set(PUBLIC_ONLY_DEPTH.get() + 1);
        return () -> {
            int next = PUBLIC_ONLY_DEPTH.get() - 1;
            if (next <= 0) PUBLIC_ONLY_DEPTH.remove();
            else PUBLIC_ONLY_DEPTH.set(next);
        };
    }

    public static ExecutorService newPublicOnlyHttpExecutor(String namePrefix) {
        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(() -> {
                try (GuardScope ignored = enterPublicOnlyScope(true)) {
                    runnable.run();
                }
            }, namePrefix + "-" + GUARDED_THREAD_SEQ.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
            2,
            32,
            60L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(256),
            threadFactory,
            new ThreadPoolExecutor.CallerRunsPolicy()
        ) {
            @Override
            public void execute(Runnable command) {
                super.execute(() -> {
                    try (GuardScope ignored = enterPublicOnlyScope(true)) {
                        command.run();
                    }
                });
            }
        };
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    static InetAddress[] consumePinnedAddresses(String host) {
        if (host == null) return null;
        String key = normalizeHostKey(host);
        PinnedResolution entry = PINNED_RESOLUTIONS.get(key);
        if (entry == null) return null;
        if (System.nanoTime() > entry.expiresAtNanos()) {
            PINNED_RESOLUTIONS.remove(key, entry);
            return null;
        }
        return entry.addresses().clone();
    }

    private static String normalizeHostKey(String host) {
        String clean = host.startsWith("[") && host.endsWith("]")
            ? host.substring(1, host.length() - 1)
            : host;
        return clean.trim().toLowerCase(Locale.ROOT);
    }

    private NetworkAddressGuard() {}

    public static void verifyHttpUri(URI uri, boolean allowPrivateNetwork, boolean requireHttpsInStrictMode, String label) {
        if (uri == null || uri.getHost() == null || uri.getUserInfo() != null
            || !Set.of("http", "https").contains(uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT))) {
            throw new AccessDeniedException(422, label + " must be an HTTP(S) URL without embedded credentials");
        }
        if (allowPrivateNetwork) return;
        if (requireHttpsInStrictMode && !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new AccessDeniedException(422, label + " must use HTTPS");
        }
        verifyAndPinHost(uri.getHost(), false, label);
    }

    public static void verifyHostAllowed(String host, boolean allowPrivateNetwork, String label) {
        verifyAndPinHost(host, allowPrivateNetwork, label);
    }

    public static InetAddress[] verifyAndPinHost(String host, boolean allowPrivateNetwork, String label) {
        if (host == null || host.isBlank()) {
            throw new AccessDeniedException(422, label + " host is required");
        }
        String cleanHost = host.startsWith("[") && host.endsWith("]")
            ? host.substring(1, host.length() - 1)
            : host;
        if (cleanHost.isBlank() || cleanHost.matches(".*[()=;\\s@/?#\\\\].*")) {
            throw new AccessDeniedException(422, "Malformed " + label + " host");
        }
        if (allowPrivateNetwork) {
            return new InetAddress[0];
        }
        try {
            InetAddressResolver builtin = BUILTIN_RESOLVER;
            InetAddress[] addresses = builtin != null
                ? builtin.lookupByName(cleanHost, LookupPolicy.of(LookupPolicy.IPV4 | LookupPolicy.IPV6)).toArray(InetAddress[]::new)
                : InetAddress.getAllByName(cleanHost);
            if (addresses == null || addresses.length == 0) {
                throw new AccessDeniedException(422, "Unable to resolve " + label + " host");
            }
            for (InetAddress address : addresses) {
                if (isBlockedAddress(address)) {
                    throw new AccessDeniedException(422, "Private-network " + label + " targets are disabled");
                }
            }
            if (PINNED_RESOLUTIONS.size() >= MAX_PINNED_HOSTS) {
                PINNED_RESOLUTIONS.clear();
            }
            PINNED_RESOLUTIONS.put(normalizeHostKey(cleanHost), new PinnedResolution(addresses.clone(), System.nanoTime() + PIN_TTL_NANOS));
            return addresses.clone();
        } catch (AccessDeniedException error) {
            throw error;
        } catch (Exception error) {
            throw new AccessDeniedException(422, "Unable to resolve " + label + " host");
        }
    }

    public static boolean isBlockedAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
            || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (address instanceof Inet4Address || bytes.length == 4) {
            return isBlockedIpv4(bytes[0] & 0xFF, bytes[1] & 0xFF, bytes[2] & 0xFF, bytes[3] & 0xFF);
        }
        if (address instanceof Inet6Address || bytes.length == 16) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            // IPv6 ULA fc00::/7 (covers AWS IPv6 IMDS fd00:ec2::254)
            if ((b0 & 0xFE) == 0xFC) return true;
            // IPv6 6to4 2002::/16 (embeds IPv4 in bytes 2..5)
            if (b0 == 0x20 && b1 == 0x02) return true;
            // IPv6 Teredo 2001:0000::/32
            if (b0 == 0x20 && b1 == 0x01 && bytes[2] == 0x00 && bytes[3] == 0x00) return true;
            // IPv6 Documentation prefix 2001:db8::/32 (RFC 3849)
            if (b0 == 0x20 && b1 == 0x01 && (bytes[2] & 0xFF) == 0x0D && (bytes[3] & 0xFF) == 0xB8) return true;
            // IPv6 Discard-Only prefix 100::/64 (RFC 6666)
            if (b0 == 0x01 && b1 == 0x00
                && bytes[2] == 0 && bytes[3] == 0 && bytes[4] == 0 && bytes[5] == 0
                && bytes[6] == 0 && bytes[7] == 0) return true;
            // IPv6 NAT64 well-known 64:ff9b::/96 (RFC 6052) and local-use 64:ff9b:1::/48 (RFC 8215)
            if (b0 == 0x00 && b1 == 0x64 && (bytes[2] & 0xFF) == 0xFF && (bytes[3] & 0xFF) == 0x9B) return true;
            // IPv4-translated IPv6 ::ffff:0:0:0/96 (RFC 2765: 0000:0000:0000:0000:ffff:0000::/96)
            boolean zeroPrefix8 = true;
            for (int i = 0; i < 8; i++) {
                if (bytes[i] != 0) { zeroPrefix8 = false; break; }
            }
            if (zeroPrefix8 && (bytes[8] & 0xFF) == 0xFF && (bytes[9] & 0xFF) == 0xFF
                && bytes[10] == 0 && bytes[11] == 0) {
                return true;
            }
            // IPv4-mapped IPv6 ::ffff:0:0/96 or IPv4-compatible ::/96
            boolean zeroPrefix = zeroPrefix8 && bytes[8] == 0 && bytes[9] == 0;
            if (zeroPrefix && ((bytes[10] == 0 && bytes[11] == 0) || ((bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF))) {
                return isBlockedIpv4(bytes[12] & 0xFF, bytes[13] & 0xFF, bytes[14] & 0xFF, bytes[15] & 0xFF);
            }
        }
        return false;
    }

    private static boolean isBlockedIpv4(int o0, int o1, int o2, int o3) {
        if (o0 == 0) return true;                                        // 0.0.0.0/8 "this network"
        if (o0 == 10) return true;                                       // 10.0.0.0/8 RFC-1918
        if (o0 == 100 && (o1 & 0xC0) == 64) return true;                 // 100.64.0.0/10 CGNAT / Alibaba IMDS
        if (o0 == 127) return true;                                      // 127.0.0.0/8 loopback
        if (o0 == 169 && o1 == 254) return true;                         // 169.254.0.0/16 link-local / cloud IMDS
        if (o0 == 172 && o1 >= 16 && o1 <= 31) return true;              // 172.16.0.0/12 RFC-1918
        if (o0 == 192 && o1 == 0 && o2 == 0) return true;                // 192.0.0.0/24 IETF protocol
        if (o0 == 192 && o1 == 168) return true;                         // 192.168.0.0/16 RFC-1918
        if (o0 == 198 && (o1 == 18 || o1 == 19)) return true;            // 198.18.0.0/15 benchmark
        if (o0 >= 224) return true;                                      // multicast + 240.0.0.0/4 reserved
        return false;
    }

    /**
     * Validates PostgreSQL/MySQL/H2 JDBC endpoints against dangerous driver parameters
     * (e.g. socketFactory, sslfactory, authenticationPluginClassName, options, autoDeserialize)
     * and enforces private-network SSRF policy on every host in the JDBC authority.
     */
    public static void verifyJdbcEndpoint(String kind, String endpoint, boolean allowPrivateNetwork, boolean allowEmbedded) {
        String value = endpoint == null ? "" : endpoint.trim();
        if (value.isBlank()) throw new AccessDeniedException(422, "Database JDBC endpoint is required");
        if (value.contains("\n") || value.contains("\r") || value.contains("\0")) {
            throw new AccessDeniedException(422, "Database JDBC endpoint contains illegal control characters");
        }
        String normalizedKind = kind == null ? "" : kind.trim().toUpperCase(Locale.ROOT);
        if ("H2".equals(normalizedKind)) {
            String lower = value.toLowerCase(Locale.ROOT);
            if (!allowEmbedded || !lower.startsWith("jdbc:h2:mem:")) {
                throw new AccessDeniedException(422, "Only in-memory H2 endpoints (jdbc:h2:mem:) are allowed when embedded databases are enabled");
            }
            if (lower.matches("(?s).*\\binit\\s*=.*") || lower.contains("script")
                || lower.contains("runscript") || lower.contains("trace_level_file")
                || lower.contains("file_lock") || lower.contains("auto_server")) {
                throw new AccessDeniedException(422, "H2 JDBC initialization, file, or remote parameters are forbidden");
            }
            return;
        }
        String expectedPrefix;
        Set<String> allowedParams;
        if ("POSTGRESQL".equals(normalizedKind)) {
            expectedPrefix = "jdbc:postgresql://";
            allowedParams = PG_ALLOWED_PARAMS;
        } else if ("MYSQL".equals(normalizedKind)) {
            expectedPrefix = "jdbc:mysql://";
            allowedParams = MYSQL_ALLOWED_PARAMS;
        } else {
            throw new AccessDeniedException(422, "Unsupported database connector kind: " + kind);
        }
        if (!value.startsWith(expectedPrefix)) {
            throw new AccessDeniedException(422, normalizedKind + " endpoint must start with " + expectedPrefix);
        }
        String rest = value.substring(expectedPrefix.length());
        int queryIdx = rest.indexOf('?');
        String authorityAndPath = queryIdx >= 0 ? rest.substring(0, queryIdx) : rest;
        String query = queryIdx >= 0 ? rest.substring(queryIdx + 1) : "";
        if (authorityAndPath.contains("@")) {
            throw new AccessDeniedException(422, "Database JDBC endpoint must not embed credentials");
        }
        int slashIdx = authorityAndPath.indexOf('/');
        String authority = slashIdx >= 0 ? authorityAndPath.substring(0, slashIdx) : authorityAndPath;
        if (authority.isBlank()) {
            throw new AccessDeniedException(422, "Database JDBC endpoint must specify a host");
        }
        for (String hostPort : authority.split(",", -1)) {
            String hp = hostPort.trim();
            if (hp.isBlank()) throw new AccessDeniedException(422, "Database JDBC endpoint contains an empty host");
            String host = extractHost(hp);
            verifyHostAllowed(host, allowPrivateNetwork, "database connector");
        }
        if (!query.isBlank()) {
            for (String pair : query.split("&")) {
                if (pair.isBlank()) continue;
                int eq = pair.indexOf('=');
                String rawKey = eq >= 0 ? pair.substring(0, eq) : pair;
                String decodedKey;
                try {
                    decodedKey = URLDecoder.decode(rawKey, StandardCharsets.UTF_8).trim().toLowerCase(Locale.ROOT);
                } catch (IllegalArgumentException error) {
                    throw new AccessDeniedException(422, "Malformed percent-encoding in JDBC parameter: " + rawKey);
                }
                if (!allowedParams.contains(decodedKey)) {
                    throw new AccessDeniedException(422, "Forbidden or unsupported JDBC parameter: " + rawKey);
                }
            }
        }
    }

    public static String pinJdbcEndpointIfNeeded(String kind, String endpoint, boolean allowPrivateNetwork, boolean allowEmbedded) {
        verifyJdbcEndpoint(kind, endpoint, allowPrivateNetwork, allowEmbedded);
        if (allowPrivateNetwork || !"MYSQL".equalsIgnoreCase(kind == null ? "" : kind.trim())) {
            return endpoint;
        }
        String value = endpoint.trim();
        String prefix = "jdbc:mysql://";
        String rest = value.substring(prefix.length());
        int queryIdx = rest.indexOf('?');
        String authorityAndPath = queryIdx >= 0 ? rest.substring(0, queryIdx) : rest;
        String querySuffix = queryIdx >= 0 ? rest.substring(queryIdx) : "";
        int slashIdx = authorityAndPath.indexOf('/');
        String authority = slashIdx >= 0 ? authorityAndPath.substring(0, slashIdx) : authorityAndPath;
        String pathSuffix = slashIdx >= 0 ? authorityAndPath.substring(slashIdx) : "";
        StringBuilder pinnedAuthority = new StringBuilder();
        for (String hostPort : authority.split(",", -1)) {
            String hp = hostPort.trim();
            String host = extractHost(hp);
            String portSuffix = extractPortSuffix(hp);
            InetAddress verified = verifyAndPinHost(host, false, "database connector")[0];
            String ipLiteral = verified instanceof Inet6Address
                ? "[" + verified.getHostAddress() + "]"
                : verified.getHostAddress();
            if (!pinnedAuthority.isEmpty()) pinnedAuthority.append(',');
            pinnedAuthority.append(ipLiteral).append(portSuffix);
        }
        return prefix + pinnedAuthority + pathSuffix + querySuffix;
    }

    private static String extractHost(String hostPort) {
        if (hostPort.startsWith("[")) {
            int close = hostPort.indexOf(']');
            if (close < 0) throw new AccessDeniedException(422, "Malformed IPv6 host in JDBC endpoint");
            return hostPort.substring(1, close);
        }
        int colon = hostPort.lastIndexOf(':');
        return colon > 0 ? hostPort.substring(0, colon) : hostPort;
    }

    private static String extractPortSuffix(String hostPort) {
        if (hostPort.startsWith("[")) {
            int close = hostPort.indexOf(']');
            return close >= 0 && close + 1 < hostPort.length() ? hostPort.substring(close + 1) : "";
        }
        int colon = hostPort.lastIndexOf(':');
        return colon > 0 ? hostPort.substring(colon) : "";
    }
}
