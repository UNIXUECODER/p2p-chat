plugins {
    java
    application
}

dependencies {
    implementation(project(":core-model"))
    implementation(project(":core-identity"))
    implementation(project(":core-network"))
    implementation(project(":core-crypto"))
    implementation(project(":core-storage"))
    implementation(project(":core-filetransfer"))
    implementation(project(":core-messaging"))
    implementation(project(":core-discovery"))
    implementation("io.netty:netty-codec-http:4.2.10.Final")
    implementation("org.slf4j:slf4j-api:2.0.9")
    implementation("ch.qos.logback:logback-classic:1.5.12")
    testImplementation(project(":relay-server"))
}

application {
    mainClass.set("com.p2pchat.daemon.DaemonMain")
}

tasks.register<JavaExec>("runDaemon") {
    group = "p2p-chat"
    description = "Runs the production P2P Chat node daemon (DaemonMain). Optional: " +
            "-Pdaemonargs=\"--data-dir <dir> --listen-port 9300 --rpc-port 9400 --relay <multiaddr>\" " +
            "-PallowLoopback=true (local development only)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.DaemonMain")
    (project.findProperty("daemonargs") as String?)?.let { args = it.trim().split(Regex("\\s+")) }
    if (project.findProperty("allowLoopback") == "true") {
        systemProperty("p2pchat.allowLoopbackDials", "true")
    }
}

tasks.register<JavaExec>("rpc") {
    group = "p2p-chat"
    description = "CLI JSON-RPC client for a running node-daemon (-Prpcargs=\"<options> <command>\")."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.p2pchat.daemon.DaemonRpcCli")
    (project.findProperty("rpcargs") as String?)?.let { args = it.trim().split(Regex("\\s+")) }
}
