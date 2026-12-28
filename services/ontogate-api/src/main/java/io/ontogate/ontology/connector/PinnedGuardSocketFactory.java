// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.connector;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import javax.net.SocketFactory;

import io.ontogate.ontology.security.AccessDeniedException;

/**
 * Server-controlled JDBC {@link SocketFactory} that resolves target hosts once,
 * verifies every candidate {@link InetAddress} against {@link NetworkAddressGuard#isBlockedAddress(InetAddress)},
 * and connects directly to the verified address so DNS rebinding cannot occur between validation and TCP connect.
 */
public final class PinnedGuardSocketFactory extends SocketFactory {
    public PinnedGuardSocketFactory() {}

    @Override
    public Socket createSocket() {
        return new GuardedSocket();
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        Socket socket = new GuardedSocket();
        socket.connect(new InetSocketAddress(verifyFirstAddress(host), port));
        return socket;
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
        Socket socket = new GuardedSocket();
        socket.bind(new InetSocketAddress(localHost, localPort));
        socket.connect(new InetSocketAddress(verifyFirstAddress(host), port));
        return socket;
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        requireAllowed(host);
        Socket socket = new GuardedSocket();
        socket.connect(new InetSocketAddress(host, port));
        return socket;
    }

    @Override
    public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
        requireAllowed(address);
        Socket socket = new GuardedSocket();
        socket.bind(new InetSocketAddress(localAddress, localPort));
        socket.connect(new InetSocketAddress(address, port));
        return socket;
    }

    private static InetAddress verifyFirstAddress(String host) throws UnknownHostException {
        try {
            InetAddress[] verified = NetworkAddressGuard.verifyAndPinHost(host, false, "database connector");
            return verified[0];
        } catch (AccessDeniedException denied) {
            throw new UnknownHostException(denied.getMessage());
        }
    }

    private static void requireAllowed(InetAddress address) throws UnknownHostException {
        if (address == null || NetworkAddressGuard.isBlockedAddress(address)) {
            throw new UnknownHostException("Private-network database connector targets are disabled");
        }
    }

    private static final class GuardedSocket extends Socket {
        @Override
        public void connect(SocketAddress endpoint, int timeout) throws IOException {
            if (!(endpoint instanceof InetSocketAddress inet)) {
                throw new IOException("Unsupported socket address type");
            }
            InetAddress target = inet.getAddress();
            if (target == null) {
                target = verifyFirstAddress(inet.getHostString());
            } else {
                requireAllowed(target);
            }
            super.connect(new InetSocketAddress(target, inet.getPort()), timeout);
        }
    }
}
