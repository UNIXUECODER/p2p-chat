package com.p2pchat.daemon;

import com.p2pchat.daemon.json.JsonCodec;
import com.p2pchat.daemon.json.JsonObject;
import com.p2pchat.daemon.json.JsonValue;
import com.p2pchat.model.ConversationIds;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A small command-line client for a running {@link DaemonMain}, so every RPC method can be driven
 * and every push event watched without writing a UI. Uses only the JDK ({@code
 * java.net.http.WebSocket}) and this project's own JSON codec: no new dependency.
 *
 * <p>Commands are shortcuts over the JSON-RPC methods of architecture-spec §7; {@code raw} reaches
 * any method. Push events ({@code event.*}) are printed as they arrive, prefixed {@code [event]}.
 *
 * <pre>
 *   status | identity | invite | contacts | convs
 *   add &lt;inviteCode&gt;
 *   send &lt;peerId&gt; &lt;text...&gt;          history &lt;peerId&gt; [limit]
 *   sendfile &lt;peerId&gt; &lt;path&gt;          accept &lt;transferId&gt; &lt;savePath&gt;
 *   listen                              (just print events; use --watch SECONDS)
 *   raw &lt;method&gt; [jsonParams]
 * </pre>
 */
public final class DaemonRpcCli {

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private final Map<Long, CompletableFuture<JsonObject>> pending = new ConcurrentHashMap<>();
    private final AtomicLong nextId = new AtomicLong(1);
    private WebSocket socket;

    public static void main(String[] args) throws Exception {
        System.exit(new DaemonRpcCli().run(args));
    }

    private int run(String[] args) throws Exception {
        int port = 9400;
        String token = null;
        Path tokenFile = Path.of(System.getProperty("user.home"), ".p2p-chat", "rpc-token");
        long watchSeconds = 0;

        List<String> rest = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--token" -> token = args[++i];
                case "--token-file" -> tokenFile = Path.of(args[++i]);
                case "--data-dir" -> tokenFile = Path.of(args[++i], "rpc-token");
                case "--watch" -> watchSeconds = Long.parseLong(args[++i]);
                case "-h", "--help" -> {
                    usage();
                    return 0;
                }
                default -> rest.add(args[i]);
            }
        }
        if (rest.isEmpty()) {
            usage();
            return 2;
        }
        if (token == null) {
            token = Files.readString(tokenFile, StandardCharsets.UTF_8).trim();
        }

        URI uri = URI.create("ws://127.0.0.1:" + port + DaemonMain.RPC_PATH + "?token=" + token);
        try {
            socket = HttpClient.newHttpClient().newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .buildAsync(uri, new Listener()).get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            System.err.println("could not connect to " + uri.getHost() + ":" + port + " -- is the daemon running, "
                    + "and is the token right? (" + rootMessage(e) + ")");
            return 1;
        }

        int exitCode = 0;
        String command = rest.get(0);
        if (!command.equals("listen")) {
            exitCode = execute(command, rest.subList(1, rest.size()));
        } else if (watchSeconds == 0) {
            watchSeconds = 60;
        }
        if (watchSeconds > 0) {
            System.err.println("[cli] watching for events for " + watchSeconds + " s ...");
            Thread.sleep(watchSeconds * 1000);
        }
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "bye").orTimeout(2, TimeUnit.SECONDS).exceptionally(e -> null);
        return exitCode;
    }

    private int execute(String command, List<String> a) throws Exception {
        switch (command) {
            case "status":
                return call("network.status", JsonObject.of());
            case "init": {
                JsonObject.Builder params = JsonObject.builder();
                if (!a.isEmpty()) {
                    params.put("displayName", String.join(" ", a));
                }
                return call("identity.create", params.build());
            }
            case "identity":
                return call("identity.get", JsonObject.of());
            case "invite":
                return call("identity.inviteCode", JsonObject.of());
            case "contacts":
                return call("contacts.list", JsonObject.of());
            case "verify": {
                need(a, 1, "verify <peerId> [true|false]");
                boolean verified = a.size() < 2 || Boolean.parseBoolean(a.get(1));
                return call("contacts.verify", JsonObject.builder()
                        .put("peerId", a.get(0))
                        .put("verified", verified)
                        .build());
            }
            case "safety":
                need(a, 1, "safety <peerId>");
                return call("contacts.safetyNumber", JsonObject.builder().put("peerId", a.get(0)).build());
            case "convs":
                return call("conversations.list", JsonObject.of());
            case "add":
                need(a, 1, "add <inviteCode> [--refresh]");
                return call("contacts.add", JsonObject.builder()
                        .put("inviteCode", a.get(0))
                        .put("refresh", a.size() > 1 && a.get(1).equals("--refresh"))
                        .build());
            case "send":
                need(a, 2, "send <peerId> <text...>");
                return call("messages.send", JsonObject.builder()
                        .put("conversationId", conversationWith(a.get(0)))
                        .put("content", String.join(" ", a.subList(1, a.size()))).build());
            case "retry":
                need(a, 1, "retry <messageId>");
                return call("messages.retry", JsonObject.builder().put("messageId", a.get(0)).build());
            case "cancel":
                need(a, 1, "cancel <transferId>");
                return call("files.cancel", JsonObject.builder().put("transferId", a.get(0)).build());
            case "history": {
                need(a, 1, "history <peerId> [limit]");
                JsonObject.Builder params = JsonObject.builder().put("conversationId", conversationWith(a.get(0)));
                if (a.size() > 1) {
                    params.put("limit", Long.parseLong(a.get(1)));
                }
                return call("messages.history", params.build());
            }
            case "sendfile":
                need(a, 2, "sendfile <peerId> <path>");
                return call("files.send", JsonObject.builder()
                        .put("conversationId", conversationWith(a.get(0)))
                        .put("filePath", Path.of(a.get(1)).toAbsolutePath().toString()).build());
            case "accept":
                need(a, 2, "accept <transferId> <savePath>");
                return call("files.accept", JsonObject.builder().put("transferId", a.get(0))
                        .put("savePath", Path.of(a.get(1)).toAbsolutePath().toString()).build());
            case "raw": {
                need(a, 1, "raw <method> [jsonParams]");
                JsonValue params = a.size() > 1 ? JsonCodec.parse(String.join(" ", a.subList(1, a.size()))) : JsonObject.of();
                return call(a.get(0), params);
            }
            default:
                System.err.println("unknown command: " + command);
                usage();
                return 2;
        }
    }

    /** {@code messages.*} take a conversation id; for a direct chat it is derived from both peer ids. */
    private String conversationWith(String peerId) throws Exception {
        JsonObject identity = request("identity.get", JsonObject.of());
        String own = identity.get("result").asObject().get("peerId").asString();
        return ConversationIds.direct(own, peerId);
    }

    private int call(String method, JsonValue params) throws Exception {
        JsonObject response = request(method, params);
        boolean ok = response.has("result");
        System.out.println(pretty(JsonCodec.write(ok ? response.get("result") : response.get("error"))));
        return ok ? 0 : 1;
    }

    private JsonObject request(String method, JsonValue params) throws Exception {
        long id = nextId.getAndIncrement();
        CompletableFuture<JsonObject> future = new CompletableFuture<>();
        pending.put(id, future);
        JsonObject request = JsonObject.builder()
                .put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", params).build();
        socket.sendText(JsonCodec.write(request), true).get(10, TimeUnit.SECONDS);
        try {
            return future.get(REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } finally {
            pending.remove(id);
        }
    }

    private final class Listener implements WebSocket.Listener {
        private final StringBuilder buffer = new StringBuilder();

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                String text = buffer.toString();
                buffer.setLength(0);
                handle(text);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            System.err.println("[cli] connection error: " + error);
            pending.values().forEach(f -> f.completeExceptionally(error));
        }
    }

    private void handle(String text) {
        try {
            JsonObject message = JsonCodec.parse(text).asObject();
            if (message.has("id") && !message.get("id").isNull()) {
                CompletableFuture<JsonObject> future = pending.get(message.get("id").asLong());
                if (future != null) {
                    future.complete(message);
                    return;
                }
            }
            System.out.println("[event] " + pretty(text));
        } catch (RuntimeException e) {
            System.out.println("[event] (unparseable) " + text);
        }
    }

    private static void need(List<String> a, int count, String usage) {
        if (a.size() < count) {
            throw new IllegalArgumentException("usage: " + usage);
        }
    }

    private static String rootMessage(Throwable t) {
        while (t.getCause() != null) {
            t = t.getCause();
        }
        return t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
    }

    /** Minimal indenter for compact JSON; strings are left untouched. */
    static String pretty(String json) {
        StringBuilder out = new StringBuilder();
        int depth = 0;
        boolean inString = false;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inString) {
                out.append(c);
                if (c == '\\' && i + 1 < json.length()) {
                    out.append(json.charAt(++i));
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            switch (c) {
                case '"' -> {
                    inString = true;
                    out.append(c);
                }
                case '{', '[' -> {
                    boolean empty = i + 1 < json.length() && (json.charAt(i + 1) == '}' || json.charAt(i + 1) == ']');
                    out.append(c);
                    if (!empty) {
                        out.append('\n').append("  ".repeat(++depth));
                    }
                }
                case '}', ']' -> {
                    boolean empty = out.length() > 0 && (out.charAt(out.length() - 1) == '{' || out.charAt(out.length() - 1) == '[');
                    if (!empty) {
                        out.append('\n').append("  ".repeat(--depth));
                    }
                    out.append(c);
                }
                case ',' -> out.append(",\n").append("  ".repeat(depth));
                case ':' -> out.append(": ");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    private static void usage() {
        System.err.println("""
                Usage: DaemonRpcCli [--port 9400] [--data-dir <dir> | --token-file <file> | --token <t>] [--watch SECONDS] <command>

                  status | init [displayName] | identity | invite | contacts | convs
                  add <inviteCode> [--refresh]   verify <peerId> [true|false]   safety <peerId>
                  send <peerId> <text...>        retry <messageId>              history <peerId> [limit]
                  sendfile <peerId> <path>       accept <transferId> <savePath> cancel <transferId>
                  listen                         print push events (default 60 s; or use --watch)
                  raw <method> [jsonParams]

                Token defaults to ~/.p2p-chat/rpc-token. Events (event.*) are printed as they arrive.
                """);
    }
}
