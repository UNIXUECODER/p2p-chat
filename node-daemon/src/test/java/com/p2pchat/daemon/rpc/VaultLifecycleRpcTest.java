package com.p2pchat.daemon.rpc;

import com.p2pchat.crypto.SignalIdentity;
import com.p2pchat.crypto.SignalIdentityVault;
import com.p2pchat.daemon.contact.ContactService;
import com.p2pchat.daemon.crypto.SqliteSignalProtocolStore;
import com.p2pchat.daemon.crypto.SynchronizedSignalProtocolStore;
import com.p2pchat.daemon.routing.PeerRoutingTable;
import com.p2pchat.daemon.session.DaemonEventListener;
import com.p2pchat.daemon.session.DefaultFileTransferHandler;
import com.p2pchat.daemon.session.SessionManager;
import com.p2pchat.identity.JavaIdentityService;
import com.p2pchat.model.PeerId;
import com.p2pchat.model.security.VaultKeyManager;
import com.p2pchat.network.DiscoveryController;
import com.p2pchat.network.DiscoveryLookupResult;
import com.p2pchat.network.DiscoveryRequestHandler;
import com.p2pchat.network.OnEnvelopeMessage;
import com.p2pchat.network.PeerNetworkService;
import com.p2pchat.network.RelayController;
import com.p2pchat.network.RelayEventHandler;
import com.p2pchat.storage.SqliteDatabase;
import com.p2pchat.storage.SqliteStorageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

class VaultLifecycleRpcTest {

    @Test
    void passphraseLockingTransitionsRouterThroughLockedToReadyAndProtectsKeys(@TempDir Path dataDir)
            throws Exception {
        JavaIdentityService identityService = new JavaIdentityService(dataDir);
        JsonRpcRouter firstBoot = JsonRpcRouter.uninitialized(identityService, dataDir, null);
        firstBoot.setVaultPbkdf2Iterations(10_000);

        String createResp = firstBoot.handle(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"identity.create\",\"params\":{\"displayName\":\"Alice\"}}")
                .join();
        assertThat(createResp).contains("\"displayName\":\"Alice\"");
        assertThat(firstBoot.lifecycleState()).isEqualTo(DaemonLifecycleState.READY);
        assertThat(VaultKeyManager.isPassphraseProtected(dataDir)).isFalse();

        // Lock the vault with a passphrase at runtime
        String lockResp = firstBoot.handle(
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"vault.setPassphrase\",\"params\":{\"newPassphrase\":\"vault-secret-99\"}}")
                .join();
        assertThat(lockResp).contains("\"passphraseProtected\":true");
        assertThat(VaultKeyManager.isPassphraseProtected(dataDir)).isTrue();

        // Changing passphrase without currentPassphrase must fail
        String missingCurrent = firstBoot.handle(
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"vault.setPassphrase\",\"params\":{\"newPassphrase\":\"another-secret-88\"}}")
                .join();
        assertThat(missingCurrent).contains("\"code\":-32602");

        // Simulate next daemon restart without CLI passphrase -> boots LOCKED
        JavaIdentityService restartedIdentity = new JavaIdentityService(dataDir);
        try (SqliteDatabase db = SqliteDatabase.openOrCreate(dataDir)) {
            SqliteStorageService storage = new SqliteStorageService(db);
            PeerRoutingTable routing = new PeerRoutingTable(storage);
            MinimalNetwork network = new MinimalNetwork();
            final SessionManager[] smHolder = new SessionManager[1];
            final JsonRpcRouter[] routerHolder = new JsonRpcRouter[1];

            JsonRpcRouter lockedRouter = JsonRpcRouter.locked(restartedIdentity, dataDir, masterKey -> {
                SignalIdentity sig = SignalIdentityVault.loadOrCreate(dataDir, masterKey);
                var store = new SynchronizedSignalProtocolStore(
                        new SqliteSignalProtocolStore(db, sig.keyPair(), sig.registrationId()));
                var ft = new DefaultFileTransferHandler(storage, DaemonEventListener.NONE);
                SessionManager sm = new SessionManager(network, storage, store, ft, DaemonEventListener.NONE);
                sm.start(0, restartedIdentity.rawPrivateKeySeed());
                smHolder[0] = sm;
                ContactService cs = new ContactService(
                        (addr, peer) -> CompletableFuture.completedFuture(new DiscoveryLookupResult(false, null)),
                        storage, routing, null, Duration.ofSeconds(1), System::currentTimeMillis);
                routerHolder[0].completeInitialization(sm, network, storage, routing, cs, null);
                return sm.localPeerId();
            });
            lockedRouter.setVaultPbkdf2Iterations(10_000);
            routerHolder[0] = lockedRouter;

            try {
                assertThat(lockedRouter.lifecycleState()).isEqualTo(DaemonLifecycleState.LOCKED);

                String statusWhileLocked = lockedRouter.handle(
                        "{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"network.status\",\"params\":{}}").join();
                assertThat(statusWhileLocked).contains("\"state\":\"LOCKED\"");

                String blockedRpc = lockedRouter.handle(
                        "{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"contacts.list\",\"params\":{}}").join();
                assertThat(blockedRpc).contains("\"code\":-32010");

                String wrongPass = lockedRouter.handle(
                        "{\"jsonrpc\":\"2.0\",\"id\":12,\"method\":\"vault.unlock\",\"params\":{\"passphrase\":\"wrong-pass\"}}")
                        .join();
                assertThat(wrongPass).contains("\"code\":-32010");
                assertThat(lockedRouter.lifecycleState()).isEqualTo(DaemonLifecycleState.LOCKED);

                String rightPass = lockedRouter.handle(
                        "{\"jsonrpc\":\"2.0\",\"id\":13,\"method\":\"vault.unlock\",\"params\":{\"passphrase\":\"vault-secret-99\"}}")
                        .join();
                assertThat(rightPass).contains("\"state\":\"READY\"").contains("\"locked\":false");
                assertThat(lockedRouter.lifecycleState()).isEqualTo(DaemonLifecycleState.READY);

                String contactsAfterUnlock = lockedRouter.handle(
                        "{\"jsonrpc\":\"2.0\",\"id\":14,\"method\":\"contacts.list\",\"params\":{}}").join();
                assertThat(contactsAfterUnlock).contains("\"result\":[]");
            } finally {
                if (smHolder[0] != null) {
                    smHolder[0].close();
                }
            }
        }
    }

    private static final class MinimalNetwork implements PeerNetworkService {
        @Override
        public void start(int listenPort, byte[] ed25519Seed32Bytes, OnEnvelopeMessage handler) {
        }

        @Override
        public void start(int listenPort, byte[] ed25519Seed32Bytes, OnEnvelopeMessage handler,
                          RelayEventHandler relayHandler) {
        }

        @Override
        public void start(int listenPort, byte[] ed25519Seed32Bytes, OnEnvelopeMessage envelopeHandler,
                          RelayEventHandler relayHandler, DiscoveryRequestHandler discoveryHandler) {
        }

        @Override
        public void stop() {
        }

        @Override
        public String[] listenAddresses() {
            return new String[]{"/ip4/127.0.0.1/tcp/9300/p2p/12D3KooWVaultPeer"};
        }

        @Override
        public long pingPeer(String multiaddr) {
            return 0L;
        }

        @Override
        public void sendEnvelope(String targetMultiaddr, byte[] envelopeBytes) {
        }

        @Override
        public void sendEnvelope(String targetMultiaddr, byte[] envelopeBytes, long timeoutMillis) {
        }

        @Override
        public RelayController connectToRelay(String relayMultiaddr, RelayEventHandler handler) {
            throw new UnsupportedOperationException();
        }

        @Override
        public DiscoveryController connectToDiscovery(String discoveryMultiaddr) {
            throw new UnsupportedOperationException();
        }
    }
}
