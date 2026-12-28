// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.connector;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.net.spi.InetAddressResolver;
import java.net.spi.InetAddressResolverProvider;
import java.util.Arrays;
import java.util.stream.Stream;

/**
 * Java 21 {@link InetAddressResolverProvider} that pins and enforces {@link NetworkAddressGuard}
 * inside {@link InetAddress} resolution whenever an outbound public-only connector scope is active,
 * eliminating DNS-rebinding TOCTOU windows in {@link java.net.http.HttpClient} and JDBC drivers.
 */
public final class GuardedInetAddressResolverProvider extends InetAddressResolverProvider {
    @Override
    public InetAddressResolver get(Configuration configuration) {
        InetAddressResolver builtin = configuration.builtinResolver();
        NetworkAddressGuard.installBuiltinResolver(builtin);
        return new InetAddressResolver() {
            @Override
            public Stream<InetAddress> lookupByName(String host, LookupPolicy lookupPolicy) throws UnknownHostException {
                if (!NetworkAddressGuard.isPublicOnlyScopeActive()) {
                    return builtin.lookupByName(host, lookupPolicy);
                }
                InetAddress[] pinned = NetworkAddressGuard.consumePinnedAddresses(host);
                if (pinned != null && pinned.length > 0) {
                    return Arrays.stream(pinned);
                }
                InetAddress[] resolved = builtin.lookupByName(host, lookupPolicy).toArray(InetAddress[]::new);
                if (resolved.length == 0) {
                    throw new UnknownHostException("Unable to resolve connector host");
                }
                for (InetAddress address : resolved) {
                    if (NetworkAddressGuard.isBlockedAddress(address)) {
                        throw new UnknownHostException("Private-network connector targets are disabled");
                    }
                }
                return Arrays.stream(resolved);
            }

            @Override
            public String lookupByAddress(byte[] addr) throws UnknownHostException {
                return builtin.lookupByAddress(addr);
            }
        };
    }

    @Override
    public String name() {
        return "OntoGateNetworkAddressGuardResolver";
    }
}
