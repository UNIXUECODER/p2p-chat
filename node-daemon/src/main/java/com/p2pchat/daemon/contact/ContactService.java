package com.p2pchat.daemon.contact;

import com.p2pchat.daemon.routing.PeerRoutingTable;
import com.p2pchat.discovery.DiscoveryHandles;
import com.p2pchat.discovery.DiscoveryRecord;
import com.p2pchat.discovery.DiscoveryRecordCodec;
import com.p2pchat.discovery.DiscoveryRecordException;
import com.p2pchat.discovery.SignedDiscoveryRecord;
import com.p2pchat.model.ConversationIds;
import com.p2pchat.model.MultiaddrPeerIds;
import com.p2pchat.model.PeerId;
import com.p2pchat.network.DiscoveryLookupResult;
import com.p2pchat.storage.StorageService;
import com.p2pchat.storage.model.Contact;
import com.p2pchat.storage.model.Conversation;
import com.p2pchat.storage.model.ConversationType;
import com.p2pchat.storage.model.PeerRoute;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Orchestrates {@code contacts.add} — {@code docs/M6g-gap-analysis-and-plan.md §2.1}'s flow:
 * decode invite code → discovery lookup → verify signed record → extract addresses + bundle →
 * persist contact → populate routing table. Deliberately stops there rather than also
 * establishing a Signal session, even though §2.1 offered that as an optional last step — see
 * below for why skipping it isn't just a simplification.
 *
 * <p><b>Why session establishment does NOT happen here.</b> Establishing a Signal session
 * consumes one of the peer's one-time pre-keys — a finite, not-yet-managed resource ({@code
 * PublishSignedRecordMain}'s own Javadoc names pre-key bundle refresh cadence as explicit,
 * still-unsolved M6h scope, after M6e-2 testing already hit a real bug from exactly this kind of
 * unmanaged consumption). {@code SessionManager.sendChatMessage} already has the right mechanism
 * for spending that resource exactly once, exactly when it's actually needed — its {@code
 * bundleIfNoSessionYet} parameter only establishes a session lazily, gated on {@code
 * signalStore.containsSession(remote)}, never speculatively. If {@code contacts.add} also
 * established a session eagerly, every contact added but never messaged would burn a one-time
 * prekey for nothing, compounding the exact problem M6h hasn't fixed yet rather than staying out
 * of its way. So this class persists the contact and the route — including the raw, undecoded
 * pre-key bundle bytes on {@link PeerRoute} (see that record's own Javadoc for why undecoded) —
 * and leaves the actual {@code PreKeyBundleCodec.decode} + session establishment to whatever
 * composes {@code messages.send} later (M6g-4), at the point a message is actually about to be
 * sent, reusing the exact lazy mechanism {@code sendChatMessage} already has rather than adding a
 * second path that does the same thing at the wrong time.
 *
 * <p><b>Why {@code verified} is always {@code false} on the {@link Contact} this creates.</b> A
 * verified signed discovery record proves the record wasn't forged or tampered with in transit —
 * a completely different trust dimension from {@code Contact.verified()}'s own meaning elsewhere
 * in this project (person-to-person safety-number-style confirmation, still-deferred pre-release
 * scope per the README). Setting {@code verified = true} here would conflate "this discovery
 * record's signature checks out" with "a human confirmed this really is who they claim to be" —
 * two different guarantees that happen to both involve the word "verify."
 *
 * <p><b>Why the discovery lookup is a functional interface, not a direct {@code
 * DiscoveryController} dependency.</b> Matches the pattern {@code SessionManager} already uses
 * for {@code FileTransferHandler}: a real {@code DiscoveryController} needs a live libp2p host
 * connected to a discovery server, which a unit test proving this class's own orchestration logic
 * (decode, verify, merge, persist) has no business standing up. A fake implementation returning a
 * pre-built, genuinely-signed record exercises the exact same code this class runs in production
 * — a real Ed25519 signature actually checked — just without a real network in the loop.
 */
public final class ContactService implements AutoCloseable {

    public static final Duration DEFAULT_LOOKUP_TIMEOUT = Duration.ofSeconds(10);

    /**
     * Thrown when a fetched discovery record fails signature verification, identity binding,
     * expiry, or monotonic {@code discoverySequence} rollback protection (F-9 / DR-8).
     */
    public static final class RouteVerificationException extends RuntimeException {
        public RouteVerificationException(String message) {
            super(message);
        }

        public RouteVerificationException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** A-4d: {@code discoveryAddress} is {@code InviteCode.discoveryAddress()} or fallback relay. */
    @FunctionalInterface
    public interface DiscoveryLookup {
        CompletableFuture<DiscoveryLookupResult> lookup(String discoveryAddress, String targetPeerId);
    }

    private final DiscoveryLookup discoveryLookup;
    private final StorageService storage;
    private final PeerRoutingTable routingTable;
    private final Supplier<String> defaultRelayMultiaddrSupplier;
    private final Duration lookupTimeout;
    private final LongSupplier clock;
    private final ExecutorService callbackExecutor;
    private final ConcurrentHashMap<String, Long> recentInboundHydrations = new ConcurrentHashMap<>();
    private volatile PeerId ownPeerId;

    public ContactService(DiscoveryLookup discoveryLookup, StorageService storage,
                           PeerRoutingTable routingTable, String defaultRelayMultiaddr) {
        this(discoveryLookup, storage, routingTable, defaultRelayMultiaddr, DEFAULT_LOOKUP_TIMEOUT);
    }

    public ContactService(DiscoveryLookup discoveryLookup, StorageService storage, PeerRoutingTable routingTable,
                           String defaultRelayMultiaddr, Duration lookupTimeout) {
        this(discoveryLookup, storage, routingTable, defaultRelayMultiaddr,
                lookupTimeout, System::currentTimeMillis);
    }

    public ContactService(DiscoveryLookup discoveryLookup, StorageService storage, PeerRoutingTable routingTable,
                           String defaultRelayMultiaddr, Duration lookupTimeout, LongSupplier clock) {
        this(discoveryLookup, storage, routingTable, () -> defaultRelayMultiaddr, lookupTimeout, clock, true);
    }

    /** Creates a {@link ContactService} whose fallback discovery/relay address tracks live failover updates. */
    public static ContactService withDynamicRelay(
            DiscoveryLookup discoveryLookup, StorageService storage, PeerRoutingTable routingTable,
            Supplier<String> defaultRelayMultiaddrSupplier, Duration lookupTimeout, LongSupplier clock) {
        return new ContactService(discoveryLookup, storage, routingTable,
                defaultRelayMultiaddrSupplier, lookupTimeout, clock, true);
    }

    private ContactService(DiscoveryLookup discoveryLookup, StorageService storage, PeerRoutingTable routingTable,
                           Supplier<String> defaultRelayMultiaddrSupplier, Duration lookupTimeout,
                           LongSupplier clock, boolean ignoredMarker) {
        this.discoveryLookup = discoveryLookup;
        this.storage = storage;
        this.routingTable = routingTable;
        this.defaultRelayMultiaddrSupplier = defaultRelayMultiaddrSupplier != null
                ? defaultRelayMultiaddrSupplier : () -> null;
        this.lookupTimeout = lookupTimeout;
        this.clock = clock;
        this.callbackExecutor = Executors.newFixedThreadPool(2, r -> {
            Thread thread = new Thread(r, "contact-lookup-worker");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** F-11b: configures the local peer ID so {@code contacts.add} persists the direct conversation. */
    public void setOwnPeerId(PeerId ownPeerId) {
        this.ownPeerId = ownPeerId;
    }

    @Override
    public void close() {
        callbackExecutor.shutdown();
    }

    /**
     * Resolves an invite code into a real, verified contact.
     *
     * <p>Idempotent: if the invite code's peer ID is already a contact, returns it immediately
     * as {@link ContactAddResult.Added} with no network round trip. {@code StorageService
     * .saveContact} is a plain {@code INSERT} against a {@code peer_id} primary key (see that
     * interface's own Javadoc), so a caller re-scanning the same QR code, or double-tapping
     * "add," would otherwise hit a raw SQL constraint violation instead of the harmless no-op
     * this obviously should be.
     *
     * @return a future that always resolves to a {@link ContactAddResult}, matching {@code
     *         SessionManager.sendChatMessage}'s own established convention — never completes
     *         exceptionally, for the same reason it doesn't there: a malformed invite code, an
     *         unreachable peer, or a record that fails verification are ordinary, expected
     *         outcomes of this operation, not programming bugs.
     */
    public CompletableFuture<ContactAddResult> addContact(String inviteCode) {
        return addContact(inviteCode, false);
    }

    /**
     * Resolves and saves (or optionally refreshes) a contact from {@code inviteCode}.
     *
     * @param refreshExisting when {@code true} and the contact already exists, re-queries discovery
     *                        using the invite's discovery address (or default relay), updates the
     *                        stored route and non-blank display name, and preserves {@code verified}.
     */
    /** Verified result of resolving a {@code @handle} via a discovery server without mutating contacts. */
    public record ResolvedHandle(
            PeerId peerId,
            String handle,
            String displayName,
            String directMultiaddr,
            String relayMultiaddr) {
    }

    public CompletableFuture<ContactAddResult> addContact(String inviteCode, boolean refreshExisting) {
        if (inviteCode != null) {
            String trimmed = inviteCode.trim();
            if (trimmed.startsWith("@")) {
                int secondAt = trimmed.indexOf('@', 1);
                String handlePart = secondAt > 1 ? trimmed.substring(0, secondAt) : trimmed;
                String relayOverride = secondAt > 1 ? trimmed.substring(secondAt + 1) : null;
                return addContactByHandle(handlePart, relayOverride, refreshExisting);
            }
            if (trimmed.startsWith("p2pchat://u/")) {
                return addContactFromHandleUri(trimmed, refreshExisting);
            }
            if (trimmed.startsWith("p2pchat://invite/")) {
                String rest = trimmed.substring("p2pchat://invite/".length());
                int q = rest.indexOf('?');
                if (q >= 0) {
                    rest = rest.substring(0, q);
                }
                while (rest.endsWith("/")) {
                    rest = rest.substring(0, rest.length() - 1);
                }
                inviteCode = rest;
            }
        }

        InviteCode decoded;
        try {
            decoded = InviteCodeCodec.decode(inviteCode);
        } catch (InviteCodeException e) {
            return CompletableFuture.completedFuture(
                    new ContactAddResult.Failed(ContactAddResult.Reason.MALFORMED_INVITE_CODE, e.getMessage()));
        }

        Contact existing = storage.getContact(decoded.peerId());
        if (existing != null && !refreshExisting && storage.isContactAccepted(decoded.peerId())) {
            String conversationId = ensureDirectConversation(decoded.peerId(), clock.getAsLong());
            return CompletableFuture.completedFuture(new ContactAddResult.Added(existing, List.of(), conversationId));
        }

        String discoveryAddress = decoded.discoveryAddress() != null
                ? decoded.discoveryAddress()
                : defaultRelayMultiaddrSupplier.get();
        if (discoveryAddress == null) {
            return CompletableFuture.completedFuture(new ContactAddResult.Failed(
                    ContactAddResult.Reason.NO_DISCOVERY_SERVER,
                    "Invite code has no discovery address, and this daemon has no default configured"));
        }

        return discoveryLookup.lookup(discoveryAddress, decoded.peerId().value())
                .orTimeout(lookupTimeout.toMillis(), TimeUnit.MILLISECONDS)
                .thenApplyAsync(lookupResult -> resolveLookupResult(decoded, lookupResult, existing), callbackExecutor)
                .exceptionally(throwable -> describeFailure(throwable));
    }

    /**
     * Resolves a human-readable {@code @handle} against {@code discoveryAddressOverride} (or the
     * configured default relay) and verifies the Ed25519 signature + signed handle binding without
     * mutating stored contacts. Completes with {@code null} when no peer owns the handle.
     */
    public CompletableFuture<ResolvedHandle> resolveHandle(String rawHandle, String discoveryAddressOverride) {
        final String normalized;
        try {
            normalized = DiscoveryHandles.normalizeHandle(rawHandle);
        } catch (IllegalArgumentException e) {
            return CompletableFuture.failedFuture(e);
        }
        String discoveryAddress = (discoveryAddressOverride != null && !discoveryAddressOverride.isBlank())
                ? discoveryAddressOverride.trim()
                : defaultRelayMultiaddrSupplier.get();
        if (discoveryAddress == null || discoveryAddress.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalStateException("no discovery server configured"));
        }
        return discoveryLookup.lookup(discoveryAddress, "@" + normalized)
                .orTimeout(lookupTimeout.toMillis(), TimeUnit.MILLISECONDS)
                .thenApplyAsync(lookupResult -> {
                    if (lookupResult == null || !lookupResult.found()) {
                        return null;
                    }
                    try {
                        DiscoveryRecordCodec.VerifiedDiscoveryRecord verified =
                                DiscoveryRecordCodec.verifyAndDecodeHandle(
                                        lookupResult.payload(), normalized, clock.getAsLong());
                        DiscoveryRecord rec = verified.record();
                        String direct = rec.addresses().isEmpty() ? null : rec.addresses().get(0);
                        String relay = rec.hasRelayMultiaddr() ? rec.relayMultiaddr() : null;
                        return new ResolvedHandle(
                                verified.peerId(), verified.handle(), verified.displayName(), direct, relay);
                    } catch (DiscoveryRecordException e) {
                        throw new RouteVerificationException(e.reason() + ": " + e.getMessage(), e);
                    }
                }, callbackExecutor);
    }

    /**
     * Resolves and adds a contact directly by {@code @handle} (verifying that the returned record's
     * Ed25519 signature binds both the derived {@link PeerId} and {@code EXTENSION_HANDLE}).
     */
    public CompletableFuture<ContactAddResult> addContactByHandle(
            String rawHandle, String discoveryAddressOverride, boolean refreshExisting) {
        final String normalized;
        try {
            normalized = DiscoveryHandles.normalizeHandle(rawHandle);
        } catch (IllegalArgumentException e) {
            return CompletableFuture.completedFuture(
                    new ContactAddResult.Failed(ContactAddResult.Reason.MALFORMED_INVITE_CODE, e.getMessage()));
        }
        String discoveryAddress = (discoveryAddressOverride != null && !discoveryAddressOverride.isBlank())
                ? discoveryAddressOverride.trim()
                : defaultRelayMultiaddrSupplier.get();
        if (discoveryAddress == null || discoveryAddress.isBlank()) {
            return CompletableFuture.completedFuture(new ContactAddResult.Failed(
                    ContactAddResult.Reason.NO_DISCOVERY_SERVER,
                    "No discovery address provided for @" + normalized + ", and this daemon has no default configured"));
        }

        return discoveryLookup.lookup(discoveryAddress, "@" + normalized)
                .orTimeout(lookupTimeout.toMillis(), TimeUnit.MILLISECONDS)
                .thenApplyAsync(lookupResult -> {
                    if (lookupResult == null || !lookupResult.found()) {
                        return (ContactAddResult) new ContactAddResult.Failed(
                                ContactAddResult.Reason.PEER_NOT_FOUND,
                                "No discovery record found for @" + normalized);
                    }
                    long now = clock.getAsLong();
                    DiscoveryRecordCodec.VerifiedDiscoveryRecord verified;
                    try {
                        verified = DiscoveryRecordCodec.verifyAndDecodeHandle(
                                lookupResult.payload(), normalized, now);
                        enforceNoSequenceRollback(verified.peerId(), verified.record());
                    } catch (DiscoveryRecordException e) {
                        return new ContactAddResult.Failed(
                                ContactAddResult.Reason.VERIFICATION_FAILED, e.reason() + ": " + e.getMessage());
                    } catch (RouteVerificationException e) {
                        return new ContactAddResult.Failed(
                                ContactAddResult.Reason.VERIFICATION_FAILED, e.getMessage());
                    }

                    PeerId peerId = verified.peerId();
                    if (peerId.equals(this.ownPeerId)) {
                        return new ContactAddResult.Failed(
                                ContactAddResult.Reason.MALFORMED_INVITE_CODE,
                                "Cannot add this daemon's own handle @" + normalized + " as a contact");
                    }

                    Contact existing = storage.getContact(peerId);
                    if (existing != null && !refreshExisting && storage.isContactAccepted(peerId)) {
                        String conversationId = ensureDirectConversation(peerId, now);
                        return new ContactAddResult.Added(existing, List.of(), conversationId);
                    }

                    String effectiveName = (verified.displayName() != null && !verified.displayName().isBlank())
                            ? verified.displayName()
                            : "@" + verified.handle();
                    return persistVerifiedContactAndRoute(
                            peerId, effectiveName, verified.record(), existing, now, verified.handle());
                }, callbackExecutor)
                .exceptionally(this::describeFailure);
    }

    private CompletableFuture<ContactAddResult> addContactFromHandleUri(String uriText, boolean refreshExisting) {
        try {
            URI uri = new URI(uriText);
            String path = uri.getPath();
            String handle = path != null && path.startsWith("/") ? path.substring(1) : path;
            String discoveryOverride = null;
            String rawQuery = uri.getRawQuery();
            if (rawQuery != null && !rawQuery.isBlank()) {
                for (String pair : rawQuery.split("&")) {
                    int eq = pair.indexOf('=');
                    if (eq > 0 && pair.substring(0, eq).equals("d")) {
                        discoveryOverride = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                    }
                }
            }
            return addContactByHandle(handle, discoveryOverride, refreshExisting);
        } catch (Exception e) {
            return CompletableFuture.completedFuture(new ContactAddResult.Failed(
                    ContactAddResult.Reason.MALFORMED_INVITE_CODE, "Malformed handle URI: " + e.getMessage()));
        }
    }

    /**
     * F-9: fetches, signature-checks, rollback-checks, and merges {@code targetPeerId}'s latest
     * discovery record into {@link #routingTable}. Completes with {@code null} when not found;
     * completes exceptionally on lookup failures or {@link RouteVerificationException}.
     */
    public CompletableFuture<PeerRoute> refreshRoute(PeerId targetPeerId) {
        PeerRoute existingRoute = routingTable.get(targetPeerId);
        String discoveryAddress = existingRoute != null && existingRoute.relayMultiaddr() != null
                ? existingRoute.relayMultiaddr()
                : defaultRelayMultiaddrSupplier.get();
        return discoveryLookup.lookup(discoveryAddress, targetPeerId.value())
                .orTimeout(lookupTimeout.toMillis(), TimeUnit.MILLISECONDS)
                .thenApplyAsync(lookupResult -> {
                    if (lookupResult == null || !lookupResult.found()) {
                        return null;
                    }
                    long now = clock.getAsLong();
                    DiscoveryRecord record = verifyRecordChecked(targetPeerId, lookupResult.payload(), now);
                    return routingTable.upsert(buildObservedRoute(targetPeerId, null, record, now));
                }, callbackExecutor);
    }

    /**
     * Asynchronously resolves an inbound sender's signed discovery record to populate their
     * verified {@code @handle} and display name without overwriting a user-customized contact name.
     */
    public CompletableFuture<Contact> hydrateInboundPeerProfile(PeerId senderPeerId, Runnable onUpdated) {
        if (senderPeerId == null || senderPeerId.equals(this.ownPeerId)) {
            return CompletableFuture.completedFuture(null);
        }
        Contact current = storage.getContact(senderPeerId);
        long now = clock.getAsLong();
        Long lastAttempt = recentInboundHydrations.get(senderPeerId.value());
        if (current != null && !isPlaceholderName(current.displayName(), senderPeerId) && current.handle() != null) {
            if (lastAttempt != null && now - lastAttempt < 300_000L) {
                return CompletableFuture.completedFuture(current);
            }
        } else if (lastAttempt != null && now - lastAttempt < 30_000L) {
            return CompletableFuture.completedFuture(current);
        }
        recentInboundHydrations.put(senderPeerId.value(), now);

        PeerRoute existingRoute = routingTable.get(senderPeerId);
        String discoveryAddress = existingRoute != null && existingRoute.relayMultiaddr() != null
                ? existingRoute.relayMultiaddr()
                : defaultRelayMultiaddrSupplier.get();
        if (discoveryAddress == null || discoveryAddress.isBlank()) {
            return CompletableFuture.completedFuture(current);
        }

        return discoveryLookup.lookup(discoveryAddress, senderPeerId.value())
                .orTimeout(lookupTimeout.toMillis(), TimeUnit.MILLISECONDS)
                .thenApplyAsync(lookupResult -> {
                    if (lookupResult == null || !lookupResult.found()) {
                        return null;
                    }
                    long verifiedNow = clock.getAsLong();
                    SignedDiscoveryRecord signed;
                    String verifiedHandle;
                    try {
                        signed = DiscoveryRecordCodec.verifySignedForPeer(
                                lookupResult.payload(), senderPeerId, verifiedNow);
                        enforceNoSequenceRollback(senderPeerId, signed.record());
                        // Only our own directory can say who holds a username.
                        verifiedHandle = isOwnDirectory(discoveryAddress)
                                ? DiscoveryHandles.extractHandleOrNull(signed.extensions())
                                : null;
                    } catch (DiscoveryRecordException | RouteVerificationException e) {
                        return null;
                    }
                    // The display name is whatever the peer chose to put in their record.
                    String verifiedName = ContactNames.unclaimed(
                            storage, senderPeerId, DiscoveryHandles.extractDisplayNameOrNull(signed.extensions()));

                    Contact existing = storage.getContact(senderPeerId);
                    boolean changed = false;
                    if (existing == null) {
                        String chosen = (verifiedName != null && !verifiedName.isBlank())
                                ? verifiedName
                                : (verifiedHandle != null ? "@" + verifiedHandle : senderPeerId.value());
                        storage.saveContact(new Contact(senderPeerId, chosen, false, verifiedNow, verifiedHandle));
                        storage.setContactAccepted(senderPeerId, false);
                        changed = true;
                    } else {
                        if (isPlaceholderName(existing.displayName(), senderPeerId)
                                && (verifiedName != null || verifiedHandle != null)) {
                            String chosen = verifiedName != null ? verifiedName : "@" + verifiedHandle;
                            storage.updateContactDisplayName(senderPeerId, chosen);
                            changed = true;
                        }
                        if (verifiedHandle != null && !verifiedHandle.equals(existing.handle())) {
                            storage.updateContactHandle(senderPeerId, verifiedHandle);
                            changed = true;
                        }
                    }

                    Contact updated = storage.getContact(senderPeerId);
                    routingTable.upsert(buildObservedRoute(
                            senderPeerId,
                            updated != null ? updated.displayName() : verifiedName,
                            signed.record(),
                            verifiedNow));
                    if (changed && onUpdated != null) {
                        onUpdated.run();
                    }
                    return updated;
                }, callbackExecutor)
                .exceptionally(ignored -> null);
    }

    private boolean isOwnDirectory(String discoveryAddress) {
        String own = defaultRelayMultiaddrSupplier.get();
        if (own == null) {
            return false;
        }
        String ownRelay = MultiaddrPeerIds.extractRelayPeerIdOrNull(own);
        // Dialing authenticates the relay's peer ID, so comparing IDs is enough.
        return discoveryAddress.equals(own) || (ownRelay != null
                && ownRelay.equals(MultiaddrPeerIds.extractRelayPeerIdOrNull(discoveryAddress)));
    }

    private static boolean isPlaceholderName(String name, PeerId peerId) {
        return name == null || name.isBlank() || name.equals(peerId.value()) || name.startsWith("@");
    }

    private ContactAddResult resolveLookupResult(InviteCode decoded, DiscoveryLookupResult lookupResult, Contact existing) {
        if (!lookupResult.found()) {
            return new ContactAddResult.Failed(ContactAddResult.Reason.PEER_NOT_FOUND,
                    "No discovery record found for " + decoded.peerId());
        }

        long now = clock.getAsLong();
        SignedDiscoveryRecord signed;
        String verifiedHandle;
        try {
            signed = DiscoveryRecordCodec.verifySignedForPeer(lookupResult.payload(), decoded.peerId(), now);
            enforceNoSequenceRollback(decoded.peerId(), signed.record());
            verifiedHandle = DiscoveryHandles.extractHandleOrNull(signed.extensions());
        } catch (DiscoveryRecordException e) {
            return new ContactAddResult.Failed(
                    ContactAddResult.Reason.VERIFICATION_FAILED, e.reason() + ": " + e.getMessage());
        } catch (RouteVerificationException e) {
            return new ContactAddResult.Failed(ContactAddResult.Reason.VERIFICATION_FAILED, e.getMessage());
        }

        String displayName = (decoded.displayName() != null && !decoded.displayName().isBlank())
                ? decoded.displayName()
                : DiscoveryHandles.extractDisplayNameOrNull(signed.extensions());
        return persistVerifiedContactAndRoute(
                decoded.peerId(), displayName, signed.record(), existing, now, verifiedHandle);
    }

    private ContactAddResult persistVerifiedContactAndRoute(
            PeerId peerId, String displayName, DiscoveryRecord record, Contact existing,
            long now, String verifiedHandle) {
        displayName = ContactNames.clean(displayName); // never one that poses as a username
        boolean wasUnaccepted = existing != null && !storage.isContactAccepted(peerId);
        Contact contact;
        if (existing == null) {
            // verified = false always on initial add — discovery signature != out-of-band safety-number verification.
            contact = new Contact(peerId, displayName, false, now, verifiedHandle);
            storage.saveContact(contact);
        } else {
            if (displayName != null && !displayName.isBlank()) {
                storage.updateContactDisplayName(peerId, displayName);
            }
            if (verifiedHandle != null && !verifiedHandle.isBlank()) {
                storage.updateContactHandle(peerId, verifiedHandle);
            }
            if (wasUnaccepted && (displayName == null || displayName.isBlank())) {
                storage.updateContactDisplayName(peerId, peerId.value()); // drop the name they chose
            }
            storage.setContactAccepted(peerId, true);
            Contact reloaded = storage.getContact(peerId);
            contact = reloaded != null ? reloaded : existing;
        }
        ContactNames.demoteLookalikes(storage, peerId);
        String conversationId = ensureDirectConversation(peerId, now);

        PeerRoute route = buildObservedRoute(peerId, contact.displayName(), record, now);
        routingTable.upsert(route);

        List<String> warnings = new ArrayList<>(1);
        String ownRelay = defaultRelayMultiaddrSupplier.get();
        if (route.relayMultiaddr() != null && MultiaddrPeerIds.isDistinctRelayPeer(route.relayMultiaddr(), ownRelay)) {
            warnings.add("RELAY_MISMATCH: contact uses relay "
                    + MultiaddrPeerIds.extractRelayPeerIdOrNull(route.relayMultiaddr())
                    + " while this daemon uses " + MultiaddrPeerIds.extractRelayPeerIdOrNull(ownRelay));
        }

        return new ContactAddResult.Added(contact, warnings, conversationId);
    }

    private String ensureDirectConversation(PeerId targetPeerId, long now) {
        PeerId local = this.ownPeerId;
        if (local == null) {
            return null;
        }
        String conversationId = ConversationIds.direct(local, targetPeerId);
        storage.saveConversation(new Conversation(
                conversationId, ConversationType.DIRECT, targetPeerId.value(), now));
        return conversationId;
    }

    private DiscoveryRecord verifyRecordChecked(PeerId targetPeerId, byte[] payload, long nowMillis) {
        DiscoveryRecord record;
        try {
            record = DiscoveryRecordCodec.verifyAndDecode(payload, targetPeerId, nowMillis);
        } catch (DiscoveryRecordException e) {
            throw new RouteVerificationException(e.reason() + ": " + e.getMessage(), e);
        }

        enforceNoSequenceRollback(targetPeerId, record);
        return record;
    }

    private void enforceNoSequenceRollback(PeerId targetPeerId, DiscoveryRecord record) {
        PeerRoute existingRoute = routingTable.get(targetPeerId);
        if (existingRoute != null && existingRoute.discoverySequence() > 0
                && record.sequence() < existingRoute.discoverySequence()) {
            throw new RouteVerificationException(
                    "Discovery record sequence rollback rejected for " + targetPeerId
                            + ": incoming=" + record.sequence() + " < stored=" + existingRoute.discoverySequence());
        }
    }

    private static PeerRoute buildObservedRoute(PeerId peerId, String displayName, DiscoveryRecord record, long observedAt) {
        String directMultiaddr = record.addresses().isEmpty() ? null : record.addresses().get(0);
        byte[] bundle = record.hasPreKeyBundle() ? record.preKeyBundle() : null;
        return new PeerRoute(
                peerId,
                directMultiaddr,
                record.hasRelayMultiaddr() ? record.relayMultiaddr() : null,
                displayName,
                bundle,
                observedAt,
                record.sequence(),
                bundle != null ? observedAt : 0L);
    }

    private ContactAddResult describeFailure(Throwable throwable) {
        Throwable cause = throwable instanceof CompletionException && throwable.getCause() != null
                ? throwable.getCause() : throwable;
        if (cause instanceof TimeoutException) {
            return new ContactAddResult.Failed(ContactAddResult.Reason.LOOKUP_FAILED,
                    "Discovery lookup timed out after " + lookupTimeout);
        }
        if (cause instanceof RuntimeException) {
            // Anything the discovery lookup itself threw (network error, malformed transport
            // response) — genuinely a lookup failure, not this class's own bug.
            return new ContactAddResult.Failed(ContactAddResult.Reason.LOOKUP_FAILED,
                    cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName());
        }
        // Anything else reaching here failed inside resolveLookupResult AFTER a successful,
        // verified lookup (e.g. storage.saveContact throwing) — see ContactAddResult.Reason
        // .INTERNAL_ERROR's own Javadoc for why this is kept distinct from LOOKUP_FAILED rather
        // than folded into it.
        return new ContactAddResult.Failed(ContactAddResult.Reason.INTERNAL_ERROR,
                cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName());
    }
}
