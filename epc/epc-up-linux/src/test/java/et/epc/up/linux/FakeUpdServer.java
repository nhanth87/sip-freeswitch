package et.epc.up.linux;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * In-test epc-upd daemon: a real Unix stream socket speaking the v1 ASCII protocol, with knobs to
 * delay, reject or drop replies and to push DDN lines on WATCH connections.
 */
public final class FakeUpdServer implements AutoCloseable {

    private final Path directory;
    private final boolean ownsDirectory;
    public final Path socket;
    private final ServerSocketChannel server;
    private final Thread acceptor;
    private final List<SocketChannel> clients = Collections.synchronizedList(new ArrayList<>());
    private final List<BufferedWriter> watches = Collections.synchronizedList(new ArrayList<>());

    public final List<List<String>> puts = Collections.synchronizedList(new ArrayList<>());
    public final List<Long> deletes = Collections.synchronizedList(new ArrayList<>());
    public final List<String> commands = Collections.synchronizedList(new ArrayList<>());
    public final AtomicInteger pings = new AtomicInteger();
    public final AtomicInteger flushes = new AtomicInteger();
    public final AtomicInteger statsCalls = new AtomicInteger();
    public final AtomicInteger countersCalls = new AtomicInteger();
    public final List<String> statsLines = Collections.synchronizedList(new ArrayList<>());

    public volatile String putReply = "OK";
    public volatile String delReply = "OK";
    public volatile String countersReply = "OK rx_gtpu=1 tx_gtpu=2 rx_sgi=3 tx_sgi=4 "
            + "drop_unknown_teid=5 drop_spoof=6 drop_gate=7 drop_mbr=8 drop_buffer=9 drop_malformed=10";
    public volatile long replyDelayMs;
    public volatile boolean closeAfterNextRequest;
    public volatile int sessions;
    private volatile boolean closed;

    public FakeUpdServer() throws IOException {
        this(Files.createTempDirectory("epc-upd-test").resolve("upd.sock"), true);
    }

    /** Rebinds a daemon on an existing socket path (restart tests). */
    public FakeUpdServer(Path socket) throws IOException {
        this(socket, false);
    }

    private FakeUpdServer(Path socket, boolean ownsDirectory) throws IOException {
        this.socket = socket;
        this.directory = socket.getParent();
        this.ownsDirectory = ownsDirectory;
        if (directory != null) {
            Files.createDirectories(directory);
        }
        server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        server.bind(UnixDomainSocketAddress.of(socket));
        acceptor = Thread.ofPlatform().daemon(true).name("fake-upd-accept").start(this::acceptLoop);
    }

    private void acceptLoop() {
        while (!closed) {
            try {
                SocketChannel client = server.accept();
                clients.add(client);
                Thread.ofVirtual().name("fake-upd-conn").start(() -> serve(client));
            } catch (IOException e) {
                if (!closed) {
                    throw new IllegalStateException("fake epc-upd accept failed", e);
                }
                return;
            }
        }
    }

    private void serve(SocketChannel client) {
        try (client) {
            BufferedReader in = new BufferedReader(
                    Channels.newReader(client, StandardCharsets.US_ASCII));
            BufferedWriter out = new BufferedWriter(
                    Channels.newWriter(client, StandardCharsets.US_ASCII));
            String line;
            while ((line = in.readLine()) != null) {
                if (line.startsWith("PUT ")) {
                    commands.add(line);
                    List<String> block = new ArrayList<>();
                    block.add(line);
                    String rule;
                    while ((rule = in.readLine()) != null) {
                        block.add(rule);
                        if ("END".equals(rule)) {
                            break;
                        }
                    }
                    puts.add(List.copyOf(block));
                    if (closeAfterNextRequest) {
                        closeAfterNextRequest = false;
                        return;
                    }
                    delay();
                    reply(out, putReply);
                } else if (line.startsWith("DEL ")) {
                    commands.add(line);
                    deletes.add(Long.parseUnsignedLong(line.substring("DEL seid=".length())));
                    if (closeAfterNextRequest) {
                        closeAfterNextRequest = false;
                        return;
                    }
                    delay();
                    reply(out, delReply);
                } else if ("PING".equals(line)) {
                    commands.add("PING");
                    pings.incrementAndGet();
                    delay();
                    reply(out, "OK version=1 sessions=" + sessions);
                } else if ("FLUSH".equals(line)) {
                    commands.add("FLUSH");
                    flushes.incrementAndGet();
                    delay();
                    reply(out, "OK");
                } else if ("STATS".equals(line)) {
                    commands.add("STATS");
                    statsCalls.incrementAndGet();
                    delay();
                    synchronized (statsLines) {
                        for (String statsLine : statsLines) {
                            reply(out, statsLine);
                        }
                    }
                    reply(out, "END");
                } else if ("COUNTERS".equals(line)) {
                    countersCalls.incrementAndGet();
                    delay();
                    reply(out, countersReply);
                } else if ("WATCH".equals(line)) {
                    commands.add("WATCH");
                    reply(out, "OK");
                    watches.add(out);
                    // keep the connection open; DDN pushes come from the test thread
                    while (in.readLine() != null) {
                        // no further requests on a WATCH connection
                    }
                    return;
                } else {
                    reply(out, "ERR SYNTAX unknown command");
                }
            }
        } catch (IOException e) {
            // client closed: normal end of a connection
        }
    }

    private void delay() {
        if (replyDelayMs > 0) {
            try {
                Thread.sleep(replyDelayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void reply(BufferedWriter out, String text) throws IOException {
        synchronized (out) {
            out.write(text);
            out.write('\n');
            out.flush();
        }
    }

    /** Push a DDN line on every established WATCH connection. */
    public void pushDdn(long seid, int pdrId) throws IOException {
        synchronized (watches) {
            for (BufferedWriter out : watches) {
                reply(out, "DDN seid=" + Long.toUnsignedString(seid) + " pdr=" + pdrId);
            }
        }
    }

    /** Push an Error Indication line on every established WATCH connection (TS 29.244 §5.10). */
    public void pushEi(long seid, int remoteTeid, String remoteAddress) throws IOException {
        synchronized (watches) {
            for (BufferedWriter out : watches) {
                reply(out, "EI seid=" + Long.toUnsignedString(seid) + " teid="
                        + Integer.toUnsignedString(remoteTeid) + " addr=" + remoteAddress);
            }
        }
    }

    public void awaitWatch(int count) {
        await(() -> watches.size() >= count, 5000);
    }

    public void awaitPut(int count) {
        await(() -> puts.size() >= count, 5000);
    }

    public void awaitDelete(int count) {
        await(() -> deletes.size() >= count, 5000);
    }

    public static void await(BooleanSupplier condition, long timeoutMs) {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while waiting", e);
            }
        }
        if (!condition.getAsBoolean()) {
            throw new AssertionError("condition not met within " + timeoutMs + "ms");
        }
    }

    @Override
    public void close() {
        closed = true;
        try {
            server.close();
        } catch (IOException ignored) {
            // already closed
        }
        synchronized (clients) {
            for (SocketChannel client : clients) {
                try {
                    client.close();
                } catch (IOException ignored) {
                    // best effort
                }
            }
            clients.clear();
        }
        watches.clear();
        try {
            Files.deleteIfExists(socket);
            if (ownsDirectory) {
                Files.deleteIfExists(directory);
            }
        } catch (IOException ignored) {
            // temp dir
        }
    }
}
