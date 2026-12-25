package com.p2pchat.network;

import io.libp2p.core.Connection;
import io.libp2p.core.Host;
import io.libp2p.core.StreamPromise;
import io.libp2p.core.dsl.HostBuilder;
import io.libp2p.core.multiformats.Multiaddr;
import io.libp2p.crypto.keys.Ed25519Kt;
import io.libp2p.protocol.Ping;
import io.libp2p.protocol.PingController;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

public class Libp2pNetworkService implements PeerNetworkService {

    private Host host;

    @Override
    public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage) {
        try {
            host = new HostBuilder()
                    .protocol(new Ping(), new EnvelopeBinding(onEnvelopeMessage))
                    .listen("/ip4/0.0.0.0/tcp/" + listenPort)
                    // HostBuilder.build() normally calls identity.random(keyType) internally,
                    // which is why the peer ID was different on every run. builderModifier
                    // is the escape hatch into the underlying BuilderJ/IdentityBuilder — its
                    // public `factory` property is what .random() itself sets, so overriding
                    // it here makes the SAME persisted seed the source of the peer ID instead.
                    .builderModifier(b -> b.getIdentity().setFactory(
                            () -> Ed25519Kt.unmarshalEd25519PrivateKey(identityKeySeed)
                    ))
                    .build();
            host.start().get();
        } catch (Exception e) {
            throw new RuntimeException("Failed to start libp2p host", e);
        }
    }

    @Override
    public void stop() throws Exception {
        if (host != null) {
            host.stop().get();
        }
    }

    @Override
    public String[] listenAddresses() {
        // Host.listenAddresses() already appends the PeerId to each address per its own
        // documented contract ("...with PeerId appended") — do not append it again here.
        return host.listenAddresses().stream()
                .map(Object::toString)
                .toArray(String[]::new);
    }

    @Override
    public long pingPeer(String multiaddrString) throws Exception {
        Multiaddr address = Multiaddr.fromString(resolveDnsMultiaddr(multiaddrString));
        PingController pinger = new Ping().dial(host, address).getController().get();
        return pinger.ping().get();
    }

    @Override
    public void sendEnvelope(String multiaddrString, byte[] data) throws Exception {
        Multiaddr address = Multiaddr.fromString(resolveDnsMultiaddr(multiaddrString));
        // No-op callback here: this binding instance is only used to dial out.
        // Anything the other side sends back on this particular stream isn't
        // handled — fine for M2b's one-shot proof, revisit for real two-way flow (M2c).
        EnvelopeController controller = new EnvelopeBinding((sender, incomingData) -> { })
                .dial(host, address)
                .getController()
                .get();
        try {
            controller.send(data);
        } finally {
            controller.close();
        }
    }

    @Override
    public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage,
                       RelayEventHandler relayEventHandler) {
        // Deliberately independent of the 3-arg start() above, rather than having
        // one delegate to the other — keeps that already-verified method (M1–M2c)
        // completely untouched rather than risking a subtle behavior change to it.
        try {
            host = new HostBuilder()
                    .protocol(new Ping(), new EnvelopeBinding(onEnvelopeMessage), new RelayBinding(relayEventHandler))
                    .listen("/ip4/0.0.0.0/tcp/" + listenPort)
                    .builderModifier(b -> b.getIdentity().setFactory(
                            () -> Ed25519Kt.unmarshalEd25519PrivateKey(identityKeySeed)
                    ))
                    .build();
            host.start().get();
        } catch (Exception e) {
            throw new RuntimeException("Failed to start libp2p host", e);
        }
    }

    @Override
    public RelayController connectToRelay(String relayMultiaddrString, RelayEventHandler onEvent) throws Exception {
        return connectToRelay(relayMultiaddrString, onEvent, RELAY_CONNECT_TIMEOUT.toMillis());
    }

    @Override
    public RelayController connectToRelay(String relayMultiaddrString, RelayEventHandler onEvent, long timeoutMillis)
            throws Exception {
        if (timeoutMillis <= 0) {
            throw new IllegalArgumentException("timeoutMillis must be positive");
        }
        java.time.Duration timeout = java.time.Duration.ofMillis(timeoutMillis);
        Multiaddr address = Multiaddr.fromString(resolveDnsMultiaddr(relayMultiaddrString));
        io.libp2p.core.PeerId peerId = address.getPeerId();
        if (peerId == null) {
            throw new IllegalArgumentException("Expected remote peer ID in the dial Multiaddr: " + relayMultiaddrString);
        }
        // A-4c: one overall deadline for the dial AND the stream setup. Neither future has a
        // timeout of its own, and this runs on RelaySession's single scheduler thread, so an
        // unbounded wait here would also stall every later reconnect attempt and keepalive.
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        Connection conn = awaitWithin(host.getNetwork().connect(peerId, address), deadlineNanos, timeout, "dial");
        RelayBinding binding = new RelayBinding(onEvent);
        StreamPromise<RelayController> promise = conn.muxerSession().createStream(
                Collections.singletonList(binding.toInitiator(binding.getProtocolDescriptor().getAnnounceProtocols()))
        );
        return awaitWithin(promise.getController(), deadlineNanos, timeout, "stream setup");
    }

    /** Upper bound on dial + relay-stream setup in discovery and default {@link #connectToRelay}. */
    static final java.time.Duration RELAY_CONNECT_TIMEOUT = java.time.Duration.ofSeconds(10);

    private static <T> T awaitWithin(java.util.concurrent.CompletableFuture<T> future, long deadlineNanos,
                                     java.time.Duration timeout, String what) throws Exception {
        long remainingNanos = Math.max(1L, deadlineNanos - System.nanoTime());
        try {
            return future.get(remainingNanos, TimeUnit.NANOSECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            future.cancel(true);
            throw new java.util.concurrent.TimeoutException(
                    "relay " + what + " did not complete within " + timeout);
        }
    }

    @Override
    public void sendEnvelope(String multiaddrString, byte[] data, long timeoutMillis) throws Exception {
        Multiaddr address = Multiaddr.fromString(resolveDnsMultiaddr(multiaddrString));
        java.util.concurrent.CompletableFuture<? extends EnvelopeController> ctrlFuture =
                new EnvelopeBinding((sender, incomingData) -> { })
                        .dial(host, address)
                        .getController();
        EnvelopeController controller;
        try {
            controller = ctrlFuture.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            ctrlFuture.whenComplete((lateCtrl, err) -> {
                if (lateCtrl != null) {
                    try {
                        lateCtrl.close();
                    } catch (RuntimeException ignored) {
                    }
                }
            });
            ctrlFuture.cancel(true);
            throw e;
        }
        try {
            controller.send(data);
        } finally {
            controller.close();
        }
    }

    @Override
    public DiscoveryController connectToDiscovery(String discoveryMultiaddrString) throws Exception {
        Multiaddr address = Multiaddr.fromString(resolveDnsMultiaddr(discoveryMultiaddrString));
        // The requestHandler passed here is never actually used — DiscoveryProtocol's
        // Initiator role (which is what dialing out gets you) doesn't call it at all,
        // only the Responder role does. A no-op is passed only because the constructor
        // requires something; relay-server passes a real one for its Responder role.
        DiscoveryRequestHandler unusedOnInitiatorSide = new DiscoveryRequestHandler() {
            @Override
            public void onPublish(com.p2pchat.model.PeerId publisher, byte[] payload) {
            }

            @Override
            public byte[] onLookup(String targetPeerId) {
                return null;
            }
        };
        // Open the stream directly on the connection, exactly as connectToRelay does, instead of
        // DiscoveryBinding.dial(host, address): dial() goes through the host's protocol registry,
        // and only the 5-arg start() (the relay server's) registers DiscoveryBinding. A daemon
        // started via SessionManager (3-arg start) therefore failed every discovery call with
        // NoSuchLocalProtocolException. Found by the first live DaemonMain run. This also bounds
        // the dial and stream setup, which dial().get() did not.
        io.libp2p.core.PeerId peerId = address.getPeerId();
        if (peerId == null) {
            throw new IllegalArgumentException(
                    "Expected remote peer ID in the dial Multiaddr: " + discoveryMultiaddrString);
        }
        long deadlineNanos = System.nanoTime() + RELAY_CONNECT_TIMEOUT.toNanos();
        Connection conn = awaitWithin(host.getNetwork().connect(peerId, address), deadlineNanos, RELAY_CONNECT_TIMEOUT, "dial");
        DiscoveryBinding binding = new DiscoveryBinding(unusedOnInitiatorSide);
        StreamPromise<DiscoveryController> promise = conn.muxerSession().createStream(
                Collections.singletonList(binding.toInitiator(binding.getProtocolDescriptor().getAnnounceProtocols()))
        );
        return awaitWithin(promise.getController(), deadlineNanos, RELAY_CONNECT_TIMEOUT, "stream setup");
    }

    @Override
    public void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage,
                       RelayEventHandler relayEventHandler, DiscoveryRequestHandler discoveryRequestHandler) {
        // Deliberately independent of the 3-arg and 4-arg start() above, rather than
        // having one delegate to another — keeps those already-verified methods
        // (M1–M3b) completely untouched rather than risking a subtle behavior change.
        try {
            host = new HostBuilder()
                    .protocol(new Ping(), new EnvelopeBinding(onEnvelopeMessage), new RelayBinding(relayEventHandler),
                            new DiscoveryBinding(discoveryRequestHandler))
                    .listen("/ip4/0.0.0.0/tcp/" + listenPort)
                    .builderModifier(b -> b.getIdentity().setFactory(
                            () -> Ed25519Kt.unmarshalEd25519PrivateKey(identityKeySeed)
                    ))
                    .build();
            host.start().get();
        } catch (Exception e) {
            throw new RuntimeException("Failed to start libp2p host", e);
        }
    }

    static String resolveDnsMultiaddr(String multiaddrString) throws UnknownHostException {
        if (multiaddrString == null) {
            return null;
        }
        String trimmed = multiaddrString.trim();
        final String scheme;
        final String prefix;
        if (trimmed.startsWith("/dns4/")) {
            scheme = "dns4";
            prefix = "/dns4/";
        } else if (trimmed.startsWith("/dns6/")) {
            scheme = "dns6";
            prefix = "/dns6/";
        } else if (trimmed.startsWith("/dns/")) {
            scheme = "dns";
            prefix = "/dns/";
        } else {
            return multiaddrString;
        }

        int hostStart = prefix.length();
        int slashAfterHost = trimmed.indexOf('/', hostStart);
        String host = slashAfterHost < 0 ? trimmed.substring(hostStart) : trimmed.substring(hostStart, slashAfterHost);
        String rest = slashAfterHost < 0 ? "" : trimmed.substring(slashAfterHost);
        if (host.isEmpty()) {
            throw new IllegalArgumentException("DNS multiaddr is missing hostname: " + multiaddrString);
        }

        InetAddress[] resolved = InetAddress.getAllByName(host);
        if ("dns4".equals(scheme)) {
            for (InetAddress addr : resolved) {
                if (addr instanceof Inet4Address) {
                    return "/ip4/" + addr.getHostAddress() + rest;
                }
            }
            throw new UnknownHostException("No IPv4 address found for " + host);
        }
        if ("dns6".equals(scheme)) {
            for (InetAddress addr : resolved) {
                if (addr instanceof Inet6Address) {
                    return "/ip6/" + stripIpv6Zone(addr.getHostAddress()) + rest;
                }
            }
            throw new UnknownHostException("No IPv6 address found for " + host);
        }
        for (InetAddress addr : resolved) {
            if (addr instanceof Inet4Address) {
                return "/ip4/" + addr.getHostAddress() + rest;
            }
        }
        for (InetAddress addr : resolved) {
            if (addr instanceof Inet6Address) {
                return "/ip6/" + stripIpv6Zone(addr.getHostAddress()) + rest;
            }
        }
        throw new UnknownHostException("No IP address found for " + host);
    }

    private static String stripIpv6Zone(String address) {
        int zoneIdx = address.indexOf('%');
        return zoneIdx >= 0 ? address.substring(0, zoneIdx) : address;
    }
}
