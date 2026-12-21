package com.p2pchat.daemon.discovery;

import com.p2pchat.daemon.contact.ContactAddResult;
import com.p2pchat.daemon.contact.ContactService;
import com.p2pchat.daemon.routing.PeerRoutingTable;
import com.p2pchat.identity.IdentityService;
import com.p2pchat.identity.JavaIdentityService;
import com.p2pchat.model.PeerId;
import com.p2pchat.network.DialableAddressResolver;
import com.p2pchat.network.DiscoveryRequestHandler;
import com.p2pchat.network.Libp2pNetworkService;
import com.p2pchat.network.RelayController;
import com.p2pchat.network.RelayEventHandler;
import com.p2pchat.network.RelayFrame;
import com.p2pchat.storage.SqliteDatabase;
import com.p2pchat.storage.SqliteStorageService;
import com.p2pchat.storage.StorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

class DiscoveryLiveLookupTest {

    private Libp2pNetworkService relayNet;
    private Libp2pNetworkService clientNet;
    private DiscoveryClient discoveryClient;
    private SqliteDatabase db;

    @AfterEach
    void tearDown() throws Exception {
        if (discoveryClient != null) discoveryClient.close();
        if (clientNet != null) clientNet.stop();
        if (relayNet != null) relayNet.stop();
        if (db != null) db.close();
    }

    @Test
    void unknownPeerInValidInviteCodeReturnsPeerNotFoundOverRealLibp2p(@TempDir Path tempDir) throws Exception {
        Path relayDir = Files.createDirectory(tempDir.resolve("relay"));
        IdentityService relayId = new JavaIdentityService(relayDir);
        relayId.createIdentity("relay");

        Map<String, byte[]> registry = new ConcurrentHashMap<>();
        relayNet = new Libp2pNetworkService();
        relayNet.start(0, relayId.rawPrivateKeySeed(), (s, d) -> { }, new RelayEventHandler() {
            @Override
            public void onConnected(PeerId peerId, RelayController controller) {}

            @Override
            public void onFrame(PeerId sender, RelayFrame frame) {}

            @Override
            public void onDisconnected(PeerId peerId, RelayController controller) {}
        }, new DiscoveryRequestHandler() {
            @Override
            public void onPublish(PeerId publisher, byte[] payload) {
                registry.put(publisher.value(), payload);
            }

            @Override
            public byte[] onLookup(String targetPeerId) {
                return registry.get(targetPeerId);
            }
        });

        String relayAddr = DialableAddressResolver.resolve(relayNet.listenAddresses());

        Path clientDir = Files.createDirectory(tempDir.resolve("client"));
        IdentityService clientId = new JavaIdentityService(clientDir);
        clientId.createIdentity("client");

        clientNet = new Libp2pNetworkService();
        clientNet.start(0, clientId.rawPrivateKeySeed(), (s, d) -> { });

        db = SqliteDatabase.openOrCreate(clientDir);
        StorageService storage = new SqliteStorageService(db);
        PeerRoutingTable routing = new PeerRoutingTable(storage);
        discoveryClient = new DiscoveryClient(relayAddr, clientNet::connectToDiscovery,
                Duration.ofSeconds(3), Duration.ofSeconds(3));
        ContactService contactService = new ContactService(
                (discoveryAddress, targetPeerId) -> discoveryClient.lookup(targetPeerId),
                storage, routing, relayAddr);

        String userGarbageInvite =
                "eyJwIjoiMTJEM0tvb1dEZ1IzenBjcDdjZ2pMMXpjUVdrd1hmSGF4cWtmb0g2MkRDOHczOVZENXZuayIsImQiOiIvaXA2Lzo6L3RjcC85MTAwL3AycC8xMkQzS29vV0NoVVJYeHZ3MmRSQnJVMlJCWnl6YlZ0elR4WGpkSHg1N05ycFRrODk4N0VEIiwibiI6ImFub255bW91cyJ9";

        ContactAddResult result = contactService.addContact(userGarbageInvite).get();
        assertThat(result).isInstanceOf(ContactAddResult.Failed.class);
        assertThat(((ContactAddResult.Failed) result).reason())
                .isEqualTo(ContactAddResult.Reason.PEER_NOT_FOUND);
    }
}
