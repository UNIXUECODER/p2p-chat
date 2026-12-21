plugins {
    java
    application
}

dependencies {
    implementation(project(":node-daemon"))
    implementation(project(":core-model"))
    implementation(project(":core-identity"))
    implementation(project(":core-network"))
    implementation(project(":core-crypto"))
    implementation(project(":core-storage"))
    implementation(project(":core-filetransfer"))
    implementation(project(":core-messaging"))
    implementation(project(":core-discovery"))
    implementation("org.slf4j:slf4j-api:2.0.9")
    runtimeOnly("ch.qos.logback:logback-classic:1.5.12")
}

application {
    mainClass.set("com.p2pchat.daemon.Main")
}

// Legacy M0–M6f standalone proof-of-concept and regression harnesses, isolated from production node-daemon.

tasks.register<JavaExec>("runListener") {
    group = "p2p-chat-demos"
    description = "M1: starts a libp2p node bound to persistent identity and listens for incoming pings."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.NetworkListenerMain")
    if (project.hasProperty("port")) {
        args = listOf(project.property("port") as String)
    }
    systemProperty("p2pchat.dataDir", (project.findProperty("datadir") as String?) ?: ".p2p-chat-data")
}

tasks.register<JavaExec>("runPinger") {
    group = "p2p-chat-demos"
    description = "M1: pings a peer multiaddr (-Paddr=...)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.NetworkPingerMain")
    if (project.hasProperty("addr")) {
        args = listOf(project.property("addr") as String)
    }
    systemProperty("p2pchat.dataDir", (project.findProperty("datadir") as String?) ?: ".p2p-chat-data")
}

tasks.register<JavaExec>("runCryptoDemo") {
    group = "p2p-chat-demos"
    description = "M2a: local PQXDH + Double Ratchet proof."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.CryptoDemoMain")
}

tasks.register<JavaExec>("runSecureListener") {
    group = "p2p-chat-demos"
    description = "M2c: listens for an encrypted PQXDH/Double-Ratchet message."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.SecureListenerMain")
    if (project.hasProperty("port")) {
        args = listOf(project.property("port") as String)
    }
    systemProperty("p2pchat.dataDir", (project.findProperty("datadir") as String?) ?: ".p2p-chat-data")
}

tasks.register<JavaExec>("runSecureSender") {
    group = "p2p-chat-demos"
    description = "M2c: sends one PQXDH-encrypted message (-Paddr=... -Pbundlefile=...)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.SecureSenderMain")
    val addr = project.findProperty("addr") as String?
    val bundleFile = project.findProperty("bundlefile") as String?
    val message = (project.findProperty("message") as String?) ?: "Hello — M2c secure test message."
    if (addr != null && bundleFile != null) {
        args = listOf(addr, bundleFile, message)
    }
    systemProperty("p2pchat.dataDir", (project.findProperty("datadir") as String?) ?: ".p2p-chat-data")
}

tasks.register<JavaExec>("runRelayRegister") {
    group = "p2p-chat-demos"
    description = "M3a: registers on a relay and prints delivered messages (-Prelay=...)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.RelayRegisterMain")
    if (project.hasProperty("relay")) {
        args = listOf(project.property("relay") as String)
    }
    systemProperty("p2pchat.dataDir", (project.findProperty("datadir") as String?) ?: ".p2p-chat-data")
}

tasks.register<JavaExec>("runRelayForward") {
    group = "p2p-chat-demos"
    description = "M3a: forwards one message through a relay (-Prelay=... -Ptarget=...)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.RelayForwardMain")
    val relay = project.findProperty("relay") as String?
    val target = project.findProperty("target") as String?
    val message = (project.findProperty("message") as String?) ?: "Hello — M3a relay test message."
    if (relay != null && target != null) {
        args = listOf(relay, target, message)
    }
    systemProperty("p2pchat.dataDir", (project.findProperty("datadir") as String?) ?: ".p2p-chat-data")
}

tasks.register<JavaExec>("runPersistentRelay") {
    group = "p2p-chat-demos"
    description = "A-1: holds a persistent self-reconnecting RelaySession (-Prelay=...)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.PersistentRelayMain")
    val relay = project.findProperty("relay") as String?
    val target = (project.findProperty("target") as String?) ?: ""
    val message = (project.findProperty("message") as String?) ?: ""
    if (relay != null) {
        args = listOf(relay, target, message)
    }
    systemProperty("p2pchat.dataDir", (project.findProperty("datadir") as String?) ?: ".p2p-chat-data")
}

tasks.register<JavaExec>("runReachPeer") {
    group = "p2p-chat-demos"
    description = "M3b: direct-first connection strategy with relay fallback."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.ReachPeerMain")
    val directAddr = (project.findProperty("directaddr") as String?) ?: ""
    val relay = project.findProperty("relay") as String?
    val target = project.findProperty("target") as String?
    val message = (project.findProperty("message") as String?) ?: "Hello — M3b reachability test message."
    if (relay != null && target != null) {
        args = listOf(directAddr, relay, target, message)
    }
    systemProperty("p2pchat.dataDir", (project.findProperty("datadir") as String?) ?: ".p2p-chat-data")
}

tasks.register<JavaExec>("runPublishRecord") {
    group = "p2p-chat-demos"
    description = "M3c: publishes addresses to discovery server."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.PublishRecordMain")
    val discovery = project.findProperty("discovery") as String?
    val port = (project.findProperty("port") as String?) ?: "9000"
    if (discovery != null) {
        args = listOf(discovery, port)
    }
    systemProperty("p2pchat.dataDir", (project.findProperty("datadir") as String?) ?: ".p2p-chat-data")
}

tasks.register<JavaExec>("runLookupPeer") {
    group = "p2p-chat-demos"
    description = "M3c: looks up peer record via discovery server."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.LookupPeerMain")
    val discoveryArg = project.findProperty("discovery") as String?
    val targetArg = project.findProperty("target") as String?
    if (discoveryArg != null && targetArg != null) {
        args = listOf(discoveryArg, targetArg)
    }
    systemProperty("p2pchat.dataDir", (project.findProperty("datadir") as String?) ?: ".p2p-chat-data")
}

tasks.register<JavaExec>("runStorageDemo") {
    group = "p2p-chat-demos"
    description = "M3d: SQLite StorageService round-trip demo."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.StorageDemoMain")
    systemProperty("p2pchat.dataDir", (project.findProperty("datadir") as String?) ?: ".p2p-chat-data")
}

tasks.register<JavaExec>("runChunkResumeDemo") {
    group = "p2p-chat-demos"
    description = "M4d: SQLite file chunk resume demo."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.ChunkResumeDemoMain")
}

tasks.register<JavaExec>("runFileTransferDemo") {
    group = "p2p-chat-demos"
    description = "M4a: local file chunking + AES-256-GCM encryption demo."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.FileTransferDemoMain")
}

tasks.register<JavaExec>("runWireCodecDemo") {
    group = "p2p-chat-demos"
    description = "M4b: file-transfer wire codec demo."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.WireCodecDemoMain")
}

tasks.register<JavaExec>("runFileReceiver") {
    group = "p2p-chat-demos"
    description = "M4c/M4d: file transfer receiver demo."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.FileReceiverMain")
    val portArg = (project.findProperty("port") as String?) ?: "9100"
    val exitAfterArg = project.findProperty("exitafter") as String?
    args = if (exitAfterArg != null) listOf(portArg, exitAfterArg) else listOf(portArg)
    systemProperty("p2pchat.dataDir", (project.findProperty("datadir") as String?) ?: ".p2p-chat-data")
}

tasks.register<JavaExec>("runFileSender") {
    group = "p2p-chat-demos"
    description = "M4c/M4d: file transfer sender demo."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.FileSenderMain")
    val addrArg = project.findProperty("addr") as String?
    val bundlefileArg = project.findProperty("bundlefile") as String?
    val fileArg = project.findProperty("file") as String?
    val portArg = (project.findProperty("port") as String?) ?: "9000"
    val chunksizeArg = project.findProperty("chunksize") as String?
    if (addrArg != null && bundlefileArg != null && fileArg != null) {
        args = if (chunksizeArg != null) {
            listOf(addrArg, bundlefileArg, fileArg, portArg, chunksizeArg)
        } else {
            listOf(addrArg, bundlefileArg, fileArg, portArg)
        }
    }
    systemProperty("p2pchat.dataDir", (project.findProperty("datadir") as String?) ?: ".p2p-chat-data")
}

tasks.register<JavaExec>("runHlcDemo") {
    group = "p2p-chat-demos"
    description = "M5a: HybridLogicalClock causality & concurrency demo."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.HlcDemoMain")
}

tasks.register<JavaExec>("runChatWireCodecDemo") {
    group = "p2p-chat-demos"
    description = "M5b: chat wire payload codec demo."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.ChatWireCodecDemoMain")
}

tasks.register<JavaExec>("runChatListener") {
    group = "p2p-chat-demos"
    description = "M5c/M5d: 1:1 chat listener demo."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.ChatListenerMain")
    val portArg = (project.findProperty("port") as String?) ?: "9200"
    val replyArg = project.findProperty("reply") as String?
    val markreadArg = project.findProperty("markread") as String?
    args = if (markreadArg != null) {
        listOf(portArg, replyArg ?: "Hello back — M5c automatic reply.", markreadArg)
    } else if (replyArg != null) {
        listOf(portArg, replyArg)
    } else {
        listOf(portArg)
    }
    systemProperty("p2pchat.dataDir", (project.findProperty("datadir") as String?) ?: ".p2p-chat-data")
}

tasks.register<JavaExec>("runChatSender") {
    group = "p2p-chat-demos"
    description = "M5c/M5d: 1:1 chat sender demo."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.ChatSenderMain")
    val addrArg = project.findProperty("addr") as String?
    val bundlefileArg = project.findProperty("bundlefile") as String?
    val messageArg = (project.findProperty("message") as String?) ?: "Hello — M5c chat test message."
    val portArg = (project.findProperty("port") as String?) ?: "9201"
    val markreadArg = project.findProperty("markread") as String?
    val duplicatesendArg = project.findProperty("duplicatesend") as String?
    if (addrArg != null && bundlefileArg != null) {
        args = if (duplicatesendArg != null) {
            listOf(addrArg, bundlefileArg, messageArg, portArg, markreadArg ?: "false", duplicatesendArg)
        } else if (markreadArg != null) {
            listOf(addrArg, bundlefileArg, messageArg, portArg, markreadArg)
        } else {
            listOf(addrArg, bundlefileArg, messageArg, portArg)
        }
    }
    systemProperty("p2pchat.dataDir", (project.findProperty("datadir") as String?) ?: ".p2p-chat-data")
}

tasks.register<JavaExec>("runSessionManagerListener") {
    group = "p2p-chat-demos"
    description = "M6e-2/M6g-3: multi-session listener demo."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.SessionManagerListenerMain")
    val portArg = (project.findProperty("port") as String?) ?: "9300"
    val relayArg = (project.findProperty("relay") as String?) ?: ""
    args = listOf(portArg, relayArg)
    systemProperty("p2pchat.dataDir", (project.findProperty("datadir") as String?) ?: ".p2p-chat-data")
}

tasks.register<JavaExec>("runSessionManagerSender") {
    group = "p2p-chat-demos"
    description = "M6e-2/M6g-3: multi-session sender demo."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.SessionManagerSenderMain")
    val addrArg = project.findProperty("addr") as String?
    val bundlefileArg = project.findProperty("bundlefile") as String?
    val messageArg = project.findProperty("message") as String?
    val portArg = (project.findProperty("port") as String?) ?: "9301"
    val fileArg = (project.findProperty("file") as String?) ?: "none"
    val relayArg = (project.findProperty("relay") as String?) ?: ""
    if (addrArg != null && bundlefileArg != null && messageArg != null) {
        args = listOf(addrArg, bundlefileArg, messageArg, portArg, fileArg, relayArg)
    }
    systemProperty("p2pchat.dataDir", (project.findProperty("datadir") as String?) ?: ".p2p-chat-data")
}

tasks.register<JavaExec>("runPublishSignedRecord") {
    group = "p2p-chat-demos"
    description = "M6f: publishes an Ed25519-signed discovery record."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.PublishSignedRecordMain")
    val discovery = project.findProperty("discovery") as String?
    val port = (project.findProperty("port") as String?) ?: "9000"
    if (discovery != null) {
        args = listOf(discovery, port)
    }
    systemProperty("p2pchat.dataDir", (project.findProperty("datadir") as String?) ?: ".p2p-chat-data")
}

tasks.register<JavaExec>("runLookupSignedRecord") {
    group = "p2p-chat-demos"
    description = "M6f: looks up and verifies a signed discovery record."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.LookupSignedRecordMain")
    val discoveryArg = project.findProperty("discovery") as String?
    val targetArg = project.findProperty("target") as String?
    if (discoveryArg != null && targetArg != null) {
        args = listOf(discoveryArg, targetArg)
    }
    systemProperty("p2pchat.dataDir", (project.findProperty("datadir") as String?) ?: ".p2p-chat-data")
}
