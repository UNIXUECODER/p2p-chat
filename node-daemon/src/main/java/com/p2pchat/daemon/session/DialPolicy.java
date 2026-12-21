package com.p2pchat.daemon.session;

import com.p2pchat.model.PeerId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * F-6 (pre-m6h-hardening-plan.md): decides whether the daemon may open an outbound connection to
 * an address that came <i>from inside a peer's message</i>.
 *
 * <p>Before this, the handshake reply, the delivery receipt and a file chunk request each dialed
 * whatever address the peer wrote into its message, so one message could make this node open
 * connections to any host and port (port scanning and reflection from the victim's IP, and
 * disclosing that IP to an arbitrary host). Under hardening rule R-3 an address in a message is a
 * <b>claim</b>, so it is checked against what the transport actually authenticated.
 *
 * <p>The rules, in order. An address is accepted only if it:
 * <ol>
 *   <li>is a plain {@code /ip4|ip6/<literal>/tcp/<port>/p2p/<id>} multiaddr, in canonical form --
 *       DNS ({@code /dns*}) is refused outright, because filtering a name proves nothing about what
 *       it resolves to ({@code /dns4/localhost} would walk straight past an address-class filter),
 *       and anything not strictly canonical is refused so the policy and the dialer cannot read one
 *       string two ways (e.g. {@code 127.1}, {@code 0x7f.0.0.1}, {@code 010.0.0.1});</li>
 *   <li>names the authenticated sender in its {@code /p2p/} component. This proves <i>who
 *       answers</i>, not that no connection is attempted -- the TCP connect happens before the
 *       Noise handshake can fail -- so the address class must still be filtered;</li>
 *   <li>is not loopback, unspecified, link-local, multicast or reserved, nor an IPv6 form that
 *       embeds an IPv4 address through a compatibility or translation prefix (an IPv4-mapped form
 *       is first normalised to IPv4 and judged as IPv4). Loopback alone can be allowed with the
 *       {@code allowLoopback} development flag;</li>
 *   <li>if it is private (RFC 1918, ULA, or CGNAT 100.64/10), lies on a subnet one of this node's
 *       own interfaces is attached to. LAN chat keeps working; probing of unattached corporate
 *       ranges does not.</li>
 * </ol>
 * Public addresses are accepted: a peer with a public address is legitimate, and limiting how
 * often one peer can trigger dials is a separate item (rate limiting).
 *
 * <p>A refused address is never an error for the message: callers pass {@code null} to the send
 * path, which skips the direct attempt and uses the relay session (see {@code
 * ConnectionStrategy#send}).
 *
 * <p>This class judges <i>an address string and the peer it claims to belong to</i>; it knows
 * nothing about where the address came from, so finding F-10b (addresses stored from invite codes
 * and discovery records) can use the same rules.
 */
public final class DialPolicy {

    private static final Logger log = LoggerFactory.getLogger(DialPolicy.class);

    /** The subnets this node's own network interfaces are attached to. Injected so tests don't depend on the host. */
    public interface LocalSubnets {
        List<Subnet> attachedSubnets();
    }

    /** An address and prefix length, i.e. a subnet one of this node's interfaces sits on. */
    public record Subnet(InetAddress address, int prefixLength) {
        public boolean contains(InetAddress other) {
            byte[] a = address.getAddress();
            byte[] b = other.getAddress();
            if (a.length != b.length) {
                return false;
            }
            int fullBytes = prefixLength / 8;
            for (int i = 0; i < fullBytes && i < a.length; i++) {
                if (a[i] != b[i]) {
                    return false;
                }
            }
            int remainingBits = prefixLength % 8;
            if (remainingBits == 0 || fullBytes >= a.length) {
                return true;
            }
            int mask = (0xFF << (8 - remainingBits)) & 0xFF;
            return (a[fullBytes] & mask) == (b[fullBytes] & mask);
        }
    }

    /** The real interfaces of the machine this runs on. */
    public static final class SystemLocalSubnets implements LocalSubnets {
        @Override
        public List<Subnet> attachedSubnets() {
            List<Subnet> subnets = new ArrayList<>();
            try {
                for (NetworkInterface networkInterface : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                    if (!networkInterface.isUp() || networkInterface.isLoopback()) {
                        continue;
                    }
                    for (InterfaceAddress ia : networkInterface.getInterfaceAddresses()) {
                        subnets.add(new Subnet(ia.getAddress(), ia.getNetworkPrefixLength()));
                    }
                }
            } catch (SocketException e) {
                return List.of(); // can't tell: fail closed, so private addresses are refused
            }
            return subnets;
        }
    }

    /** The verdict, with a human-readable reason for logs and tests. */
    public record Decision(boolean allowed, String reason) {
        static Decision allow() {
            return new Decision(true, "allowed");
        }

        static Decision refuse(String reason) {
            return new Decision(false, reason);
        }
    }

    public static final int DEFAULT_MAX_PEER_DIALS_PER_WINDOW = 12;
    public static final Duration DEFAULT_DIAL_RATE_WINDOW = Duration.ofSeconds(10);

    private static final Pattern IPV4 =
            Pattern.compile("^(0|[1-9][0-9]{0,2})\\.(0|[1-9][0-9]{0,2})\\.(0|[1-9][0-9]{0,2})\\.(0|[1-9][0-9]{0,2})$");
    private static final Pattern IPV6_CHARS = Pattern.compile("^[0-9A-Fa-f:.]+$");
    private static final Pattern PORT = Pattern.compile("^[1-9][0-9]{0,4}$");

    private final LocalSubnets localSubnets;
    private final boolean allowLoopback;
    private final boolean permitAll;
    private final PeerDialRateLimiter rateLimiter;

    private DialPolicy(LocalSubnets localSubnets, boolean allowLoopback, boolean permitAll,
                       int maxPeerDialsPerWindow, Duration dialRateWindow, LongSupplier clock) {
        this.localSubnets = localSubnets;
        this.allowLoopback = allowLoopback;
        this.permitAll = permitAll;
        this.rateLimiter = maxPeerDialsPerWindow > 0 && dialRateWindow != null && !dialRateWindow.isZero()
                ? new PeerDialRateLimiter(maxPeerDialsPerWindow, dialRateWindow.toMillis(), clock)
                : null;
    }

    /**
     * The production policy.
     *
     * @param allowLoopback development only: lets 127.0.0.0/8 and ::1 through, so two daemons on one
     *                      machine with no LAN can still talk. Everything else stays blocked.
     */
    public static DialPolicy strict(LocalSubnets localSubnets, boolean allowLoopback) {
        return strict(localSubnets, allowLoopback,
                DEFAULT_MAX_PEER_DIALS_PER_WINDOW, DEFAULT_DIAL_RATE_WINDOW, System::currentTimeMillis);
    }

    /** Strict policy with configurable per-peer dial rate limiting (F-6). */
    public static DialPolicy strict(LocalSubnets localSubnets, boolean allowLoopback,
                                    int maxPeerDialsPerWindow, Duration dialRateWindow, LongSupplier clock) {
        if (maxPeerDialsPerWindow < 1) {
            throw new IllegalArgumentException("maxPeerDialsPerWindow must be positive");
        }
        return new DialPolicy(Objects.requireNonNull(localSubnets, "localSubnets"), allowLoopback, false,
                maxPeerDialsPerWindow, Objects.requireNonNull(dialRateWindow, "dialRateWindow"),
                Objects.requireNonNull(clock, "clock"));
    }

    /**
     * Accepts every address. Exists for tests that are about something other than address policy;
     * the name is deliberately blunt so its use is obvious in review. Never use it in production wiring.
     */
    public static DialPolicy permitAll() {
        return new DialPolicy(List::of, true, true, 0, Duration.ZERO, System::currentTimeMillis);
    }

    /**
     * The call-site API for inbound peer-supplied addresses: returns {@code address} if the daemon
     * may dial it (passing both address validation and per-peer rate limiting), otherwise {@code null}.
     */
    public String filter(PeerId authenticatedSender, String address, String purpose) {
        return filterInternal(authenticatedSender, address, purpose, true);
    }

    /**
     * F-6: prefers a verified discovery-route address ({@code verifiedDirectAddress}) over a
     * message-embedded {@code senderAddress}, validating whichever candidate is used.
     */
    public String filterPreferred(PeerId authenticatedSender, String verifiedDirectAddress,
                                  String messageEmbeddedAddress, String purpose) {
        if (verifiedDirectAddress != null && !verifiedDirectAddress.isBlank()) {
            String verifiedAllowed = filterInternal(authenticatedSender, verifiedDirectAddress,
                    purpose + " (verified route)", true);
            if (verifiedAllowed != null) {
                return verifiedAllowed;
            }
        }
        return filterInternal(authenticatedSender, messageEmbeddedAddress, purpose, true);
    }

    /**
     * F-10b: applies the same address-scope and canonical-literal policy to stored discovery routes
     * ({@code peer_routes}) before initiating an outbound direct dial, without burning the inbound
     * peer-triggered rate-limit budget.
     */
    public String filterRoute(PeerId targetPeer, String routeAddress, String purpose) {
        return filterInternal(targetPeer, routeAddress, purpose, false);
    }

    private String filterInternal(PeerId peer, String address, String purpose, boolean applyRateLimit) {
        if (address == null || address.isBlank()) {
            return null;
        }
        Decision decision = evaluate(peer, address);
        if (!decision.allowed()) {
            log.warn("not dialing address for {} ({}): {} (address={})",
                    purpose, peer, decision.reason(), sanitise(address));
            return null;
        }
        if (applyRateLimit && rateLimiter != null && peer != null && !rateLimiter.tryAcquire(peer.value())) {
            log.warn("dial rate limit exceeded for {} ({}) -- falling back to relay", purpose, peer);
            return null;
        }
        return address;
    }

    private static final class PeerDialRateLimiter {
        private static final int MAX_PEERS = 4096;
        private final int maxDials;
        private final long windowMs;
        private final LongSupplier clock;
        private final Map<String, long[]> windows = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, long[]> eldest) {
                return size() > MAX_PEERS;
            }
        };

        PeerDialRateLimiter(int maxDials, long windowMs, LongSupplier clock) {
            this.maxDials = maxDials;
            this.windowMs = windowMs;
            this.clock = clock;
        }

        synchronized boolean tryAcquire(String peerId) {
            long now = clock.getAsLong();
            long[] state = windows.get(peerId);
            if (state == null || now - state[0] >= windowMs) {
                windows.put(peerId, new long[]{now, 1L});
                return true;
            }
            if (state[1] >= maxDials) {
                return false;
            }
            state[1]++;
            return true;
        }
    }

    public Decision evaluate(PeerId authenticatedSender, String address) {
        if (permitAll) {
            return Decision.allow();
        }
        Objects.requireNonNull(authenticatedSender, "authenticatedSender");
        if (address == null || address.isEmpty()) {
            return Decision.refuse("empty address");
        }
        for (int i = 0; i < address.length(); i++) {
            char c = address.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return Decision.refuse("address contains control characters");
            }
        }
        if (!address.startsWith("/")) {
            return Decision.refuse("not a multiaddr");
        }

        String[] segments = address.substring(1).split("/", -1);
        if (segments.length > 0 && segments[0].startsWith("dns")) {
            return Decision.refuse("DNS addresses from peers are refused (the resolved address would bypass the filter)");
        }
        boolean hasPeerComponent = segments.length == 6;
        if (!(segments.length == 4 || hasPeerComponent)
                || !(segments[0].equals("ip4") || segments[0].equals("ip6"))
                || !segments[2].equals("tcp")
                || (hasPeerComponent && !segments[4].equals("p2p"))) {
            return Decision.refuse("unsupported address form (only /ip4|ip6/<ip>/tcp/<port>/p2p/<id> is accepted)");
        }
        if (!hasPeerComponent) {
            return Decision.refuse("missing /p2p/ component");
        }
        if (!segments[5].equals(authenticatedSender.value())) {
            return Decision.refuse("/p2p/ id does not match the authenticated sender");
        }
        if (!PORT.matcher(segments[3]).matches() || Integer.parseInt(segments[3]) > 65535) {
            return Decision.refuse("invalid port");
        }

        InetAddress ip;
        try {
            ip = parseIpLiteral(segments[0], segments[1]);
        } catch (IllegalArgumentException e) {
            return Decision.refuse(e.getMessage());
        }
        return classify(ip);
    }

    private static InetAddress parseIpLiteral(String family, String text) {
        try {
            if (family.equals("ip4")) {
                var m = IPV4.matcher(text);
                if (!m.matches()) {
                    throw new IllegalArgumentException("IPv4 address is not canonical dotted-decimal");
                }
                byte[] bytes = new byte[4];
                for (int i = 0; i < 4; i++) {
                    int octet = Integer.parseInt(m.group(i + 1));
                    if (octet > 255) {
                        throw new IllegalArgumentException("IPv4 octet out of range");
                    }
                    bytes[i] = (byte) octet;
                }
                return InetAddress.getByAddress(bytes);
            }
            // The character check guarantees a literal, so getByName can never fall back to a DNS lookup.
            if (!text.contains(":") || !IPV6_CHARS.matcher(text).matches()) {
                throw new IllegalArgumentException("malformed IPv6 literal");
            }
            // An IPv4-mapped form (::ffff:127.0.0.1, ::ffff:7f00:1) comes back as an Inet4Address,
            // so it is judged as the IPv4 address it really is.
            return InetAddress.getByName(text);
        } catch (java.net.UnknownHostException e) {
            throw new IllegalArgumentException("malformed IP literal");
        }
    }

    private Decision classify(InetAddress ip) {
        byte[] b = ip.getAddress();
        boolean isV4 = b.length == 4;

        if (ip.isLoopbackAddress()) {
            return allowLoopback ? Decision.allow() : Decision.refuse("loopback address");
        }
        if (ip.isAnyLocalAddress() || (isV4 && (b[0] & 0xFF) == 0)) {
            return Decision.refuse("unspecified address");
        }
        if (ip.isLinkLocalAddress()) {
            return Decision.refuse("link-local address");
        }
        if (ip.isMulticastAddress()) {
            return Decision.refuse("multicast address");
        }
        if (isV4 && (b[0] & 0xF0) == 0xF0) {
            return Decision.refuse("reserved address");
        }
        if (!isV4) {
            if (allZero(b, 0, 12)) {
                return Decision.refuse("IPv4-compatible IPv6 address");
            }
            if ((b[0] & 0xFF) == 0x00 && (b[1] & 0xFF) == 0x64 && (b[2] & 0xFF) == 0xFF && (b[3] & 0xFF) == 0x9B
                    && allZero(b, 4, 12)) {
                return Decision.refuse("NAT64 address (can translate to an internal IPv4 address)");
            }
        }
        if (isLocalScope(b, isV4)) {
            for (Subnet subnet : localSubnets.attachedSubnets()) {
                if (subnet.contains(ip)) {
                    return Decision.allow();
                }
            }
            return Decision.refuse("private address on a subnet this node is not attached to");
        }
        return Decision.allow();
    }

    private static boolean isLocalScope(byte[] b, boolean isV4) {
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        if (isV4) {
            return b0 == 10
                    || (b0 == 172 && (b1 & 0xF0) == 16)
                    || (b0 == 192 && b1 == 168)
                    || (b0 == 100 && (b1 & 0xC0) == 64); // CGNAT 100.64.0.0/10
        }
        return (b0 & 0xFE) == 0xFC                      // unique local fc00::/7
                || (b0 == 0xFE && (b1 & 0xC0) == 0xC0); // deprecated site-local fec0::/10
    }

    private static boolean allZero(byte[] b, int from, int toExclusive) {
        for (int i = from; i < toExclusive; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }

    /** The address is attacker-controlled: printable ASCII only, bounded, so it cannot forge log lines. */
    private static String sanitise(String address) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < address.length() && out.length() < 100; i++) {
            char c = address.charAt(i);
            out.append(c >= 0x20 && c < 0x7f ? c : '?');
        }
        if (address.length() > 100) {
            out.append("...");
        }
        return out.toString();
    }
}
