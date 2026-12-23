package et.epc.up.linux;

import java.io.EOFException;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Client of the epc-upd user-plane daemon control protocol (v1): one ASCII-line request/reply
 * protocol over a Unix stream socket (default {@code /run/epc-upd.sock}, {@code EPC_UPD_SOCK}).
 *
 * <p>Thread-safe: requests borrow a pooled connection (the daemon answers requests on one
 * connection in order), a broken connection is dropped and the request retried once on a fresh
 * one. Connect and read are bounded (1 s by default) so a dead daemon never blocks a caller
 * forever. {@link #watch(Consumer)} holds its own long-lived connection for asynchronous
 * {@code DDN} pushes.
 */
public final class UpdClient implements AutoCloseable {

    public static final Path DEFAULT_SOCKET = Path.of("/run/epc-upd.sock");
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(1);
    public static final String ENV_SOCKET = "EPC_UPD_SOCK";

    private static final Logger LOG = LogManager.getLogger(UpdClient.class);
    private static final Duration WATCH_BACKOFF = Duration.ofMillis(200);
    private static final int MAX_IDLE_CONNECTIONS = 4;

    private final UnixDomainSocketAddress address;
    private final Duration connectTimeout;
    private final Duration readTimeout;
    private final Deque<Conn> idle = new ArrayDeque<>();
    private final AtomicBoolean failedSince = new AtomicBoolean();
    private final Set<Watch> watches = ConcurrentHashMap.newKeySet();
    private volatile Runnable reconnectListener;
    private volatile boolean closed;

    public UpdClient() {
        this(DEFAULT_SOCKET);
    }

    public UpdClient(Path socket) {
        this(socket, DEFAULT_TIMEOUT, DEFAULT_TIMEOUT);
    }

    public UpdClient(Path socket, Duration connectTimeout, Duration readTimeout) {
        this.address = UnixDomainSocketAddress.of(Objects.requireNonNull(socket, "socket"));
        this.connectTimeout = requirePositive("connectTimeout", connectTimeout);
        this.readTimeout = requirePositive("readTimeout", readTimeout);
    }

    /** Unix socket this client talks to. */
    public Path socket() {
        return address.getPath();
    }

    /**
     * Called (outside every lock) after a connection is re-established following a failure:
     * the daemon lost its state, so the UP replays its sessions. Never called on the first
     * successful connection of a healthy start.
     */
    public void setReconnectListener(Runnable listener) {
        this.reconnectListener = listener;
    }

    /** {@code PING} → daemon version and installed session count. */
    public UpdPing ping() {
        return exchange("PING", conn -> {
            conn.writeLine("PING");
            Map<String, String> f = fields(ok(conn.readLine(readTimeout), "PING"));
            return new UpdPing(intField(f, "version"), intField(f, "sessions"));
        });
    }

    /** {@code PUT seid=} + rule lines + {@code END}: replaces the whole session atomically. */
    public void put(long seid, List<String> rules) {
        Objects.requireNonNull(rules, "rules");
        exchange("PUT seid=" + Long.toUnsignedString(seid), conn -> {
            conn.writeLine("PUT seid=" + Long.toUnsignedString(seid));
            for (String rule : rules) {
                conn.writeLine(rule);
            }
            conn.writeLine("END");
            ok(conn.readLine(readTimeout), "PUT");
            return null;
        });
    }

    /** {@code DEL seid=}: removes one session. */
    public void delete(long seid) {
        exchange("DEL seid=" + Long.toUnsignedString(seid), conn -> {
            conn.writeLine("DEL seid=" + Long.toUnsignedString(seid));
            ok(conn.readLine(readTimeout), "DEL");
            return null;
        });
    }

    /** {@code FLUSH}: drop every session in the daemon (used once at JVM start). */
    public void flush() {
        exchange("FLUSH", conn -> {
            conn.writeLine("FLUSH");
            ok(conn.readLine(readTimeout), "FLUSH");
            return null;
        });
    }

    /** {@code STATS}: cumulative per-URR byte/packet counters, both directions. */
    public List<UpdStatsEntry> stats() {
        return exchange("STATS", conn -> {
            conn.writeLine("STATS");
            List<UpdStatsEntry> out = new ArrayList<>();
            while (true) {
                String line = conn.readLine(readTimeout);
                if ("END".equals(line)) {
                    return List.copyOf(out);
                }
                if (line.startsWith("ERR ")) {
                    throw error(line);
                }
                if (!line.startsWith("URR ")) {
                    throw new UpdException("STATS unexpected reply: " + line);
                }
                Map<String, String> f = fields(line.substring(4));
                out.add(new UpdStatsEntry(
                        unsignedField(f, "seid"), intField(f, "id"),
                        unsignedField(f, "ul_bytes"), unsignedField(f, "dl_bytes"),
                        unsignedField(f, "ul_pkts"), unsignedField(f, "dl_pkts")));
            }
        });
    }

    /** {@code COUNTERS}: datapath packet counters. */
    public UpdCounters counters() {
        return exchange("COUNTERS", conn -> {
            conn.writeLine("COUNTERS");
            Map<String, String> f = fields(ok(conn.readLine(readTimeout), "COUNTERS"));
            return new UpdCounters(
                    unsignedField(f, "rx_gtpu"), unsignedField(f, "tx_gtpu"),
                    unsignedField(f, "rx_sgi"), unsignedField(f, "tx_sgi"),
                    unsignedField(f, "drop_unknown_teid"), unsignedField(f, "drop_spoof"),
                    unsignedField(f, "drop_gate"), unsignedField(f, "drop_mbr"),
                    unsignedField(f, "drop_buffer"), unsignedField(f, "drop_malformed"));
        });
    }

    /**
     * {@code WATCH}: opens a dedicated connection and delivers every {@code DDN seid= pdr=} push
     * to {@code listener} until {@link Watch#close()}. Reconnects (and re-sends WATCH) after a
     * daemon restart; the listener runs on the watch thread, so it must not block.
     */
    public Watch watch(Consumer<UpdDdn> listener) {
        return watch(listener, ei -> { });
    }

    /**
     * {@code WATCH} with both push types: downlink data ({@code DDN}) and GTP-U Error Indication
     * reports ({@code EI seid= teid= addr=}, TS 29.244 §5.10).
     */
    public Watch watch(Consumer<UpdDdn> ddnListener, Consumer<UpdErrorIndication> eiListener) {
        Objects.requireNonNull(ddnListener, "ddnListener");
        Objects.requireNonNull(eiListener, "eiListener");
        if (closed) {
            throw new UpdException("epc-upd client is closed");
        }
        Watch watch = new Watch(ddnListener, eiListener);
        watches.add(watch);
        watch.start();
        return watch;
    }

    @Override
    public void close() {
        closed = true;
        List<Watch> open = new ArrayList<>(watches);
        watches.clear();
        open.forEach(Watch::close);
        List<Conn> pooled;
        synchronized (idle) {
            pooled = new ArrayList<>(idle);
            idle.clear();
        }
        pooled.forEach(Conn::close);
    }

    private interface Exchange<T> {
        T run(Conn conn) throws IOException;
    }

    private <T> T exchange(String what, Exchange<T> exchange) {
        boolean retried = false;
        while (true) {
            if (closed) {
                throw new UpdException("epc-upd client is closed");
            }
            Conn conn = null;
            try {
                conn = borrow();
                T out = exchange.run(conn);
                release(conn);
                return out;
            } catch (UpdError e) {
                release(conn);
                throw e;
            } catch (IOException e) {
                failed();
                discard(conn);
                if (!retried) {
                    retried = true;
                    continue;
                }
                throw new UpdException("epc-upd " + what + " failed: " + e, e);
            } catch (RuntimeException e) {
                discard(conn);
                throw e;
            }
        }
    }

    private Conn borrow() throws IOException {
        synchronized (idle) {
            Conn conn = idle.pollFirst();
            if (conn != null) {
                return conn;
            }
        }
        return open();
    }

    private void release(Conn conn) {
        if (conn == null) {
            return;
        }
        synchronized (idle) {
            if (!closed && idle.size() < MAX_IDLE_CONNECTIONS) {
                idle.addFirst(conn);
                return;
            }
        }
        conn.close();
    }

    private void discard(Conn conn) {
        if (conn != null) {
            conn.close();
        }
    }

    private Conn open() throws IOException {
        Conn conn = Conn.open(address, connectTimeout, readTimeout);
        connected();
        return conn;
    }

    private void connected() {
        if (failedSince.getAndSet(false)) {
            Runnable listener = reconnectListener;
            if (listener != null) {
                try {
                    listener.run();
                } catch (RuntimeException e) {
                    LOG.warn("epc-upd reconnect listener failed: {}", e.toString());
                }
            }
        }
    }

    private void failed() {
        failedSince.set(true);
    }

    private static Map<String, String> fields(String line) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String token : line.trim().split(" +")) {
            if (token.isEmpty()) {
                continue;
            }
            int eq = token.indexOf('=');
            if (eq > 0) {
                out.put(token.substring(0, eq), token.substring(eq + 1));
            }
        }
        return out;
    }

    private static String ok(String line, String what) {
        if (line.startsWith("ERR ")) {
            throw error(line);
        }
        if (!line.startsWith("OK")) {
            throw new UpdException(what + " unexpected reply: " + line);
        }
        return line.length() <= 2 ? "" : line.substring(3);
    }

    private static UpdError error(String line) {
        String rest = line.length() <= 4 ? "" : line.substring(4).trim();
        int space = rest.indexOf(' ');
        String code = space < 0 ? rest : rest.substring(0, space);
        String text = space < 0 ? "" : rest.substring(space + 1);
        return new UpdError(code, text);
    }

    private static UpdDdn parseDdn(String line) {
        Map<String, String> f = fields(line.substring(4));
        return new UpdDdn(unsignedField(f, "seid"), intField(f, "pdr"));
    }

    private static UpdErrorIndication parseEi(String line) {
        Map<String, String> f = fields(line.substring(3));
        try {
            return new UpdErrorIndication(unsignedField(f, "seid"), intField(f, "teid"),
                    java.net.InetAddress.getByName(required(f, "addr")));
        } catch (java.net.UnknownHostException e) {
            throw new UpdException("epc-upd bad EI address", e);
        }
    }

    private static int intField(Map<String, String> f, String name) {
        String v = required(f, name);
        try {
            return Integer.parseUnsignedInt(v);
        } catch (NumberFormatException e) {
            throw new UpdException("epc-upd bad " + name + "=" + v, e);
        }
    }

    private static long unsignedField(Map<String, String> f, String name) {
        String v = required(f, name);
        try {
            return Long.parseUnsignedLong(v);
        } catch (NumberFormatException e) {
            throw new UpdException("epc-upd bad " + name + "=" + v, e);
        }
    }

    private static String required(Map<String, String> f, String name) {
        String v = f.get(name);
        if (v == null) {
            throw new UpdException("epc-upd reply misses " + name);
        }
        return v;
    }

    private static Duration requirePositive(String name, Duration value) {
        Objects.requireNonNull(value, name);
        if (value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    /** Long-lived WATCH connection; close it to stop the reader thread. */
    public final class Watch implements AutoCloseable {

        private final Consumer<UpdDdn> listener;
        private final Consumer<UpdErrorIndication> eiListener;
        private final java.util.concurrent.CountDownLatch watching =
                new java.util.concurrent.CountDownLatch(1);
        private final Thread thread;
        private volatile Conn conn;
        private volatile boolean watchClosed;

        private Watch(Consumer<UpdDdn> listener, Consumer<UpdErrorIndication> eiListener) {
            this.listener = listener;
            this.eiListener = eiListener;
            this.thread = Thread.ofPlatform().daemon(true).name("epc-upd-watch").unstarted(this::run);
        }

        private void start() {
            thread.start();
        }

        /** True once the daemon accepted WATCH on a connection (tests / status). */
        public boolean isWatching() {
            return watching.getCount() == 0;
        }

        public boolean awaitWatching(long timeoutMs) {
            try {
                return watching.await(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        @Override
        public void close() {
            watchClosed = true;
            watches.remove(this);
            Conn c = conn;
            if (c != null) {
                c.close();
            }
            thread.interrupt();
        }

        private void run() {
            while (!watchClosed && !closed) {
                Conn c = null;
                try {
                    c = open();
                    conn = c;
                    c.writeLine("WATCH");
                    ok(c.readLine(readTimeout), "WATCH");
                    watching.countDown();
                    while (!watchClosed) {
                        String line = c.readLine(null);
                        if (line.startsWith("DDN ")) {
                            listener.accept(parseDdn(line));
                        } else if (line.startsWith("EI ")) {
                            eiListener.accept(parseEi(line));
                        } else if (line.startsWith("ERR ")) {
                            throw error(line);
                        } else {
                            LOG.debug("epc-upd watch ignoring {}", line);
                        }
                    }
                } catch (IOException | RuntimeException e) {
                    if (!watchClosed) {
                        failed();
                        LOG.debug("epc-upd watch link lost: {}", e.toString());
                        sleepQuietly(WATCH_BACKOFF);
                    }
                } finally {
                    conn = null;
                    if (c != null) {
                        c.close();
                    }
                }
            }
        }
    }

    private static void sleepQuietly(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** One request/reply connection; used by one thread at a time. */
    private static final class Conn {

        private static final int BUFFER = 8192;

        private final SocketChannel channel;
        private final Selector selector;
        private final SelectionKey key;
        private final Duration readTimeout;
        private final ByteBuffer buffer = ByteBuffer.allocate(BUFFER);
        private final StringBuilder line = new StringBuilder();
        private volatile boolean closed;

        private Conn(SocketChannel channel, Selector selector, SelectionKey key, Duration readTimeout) {
            this.channel = channel;
            this.selector = selector;
            this.key = key;
            this.readTimeout = readTimeout;
        }

        static Conn open(UnixDomainSocketAddress address, Duration connectTimeout,
                         Duration readTimeout) throws IOException {
            SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX);
            Selector selector = null;
            try {
                channel.configureBlocking(false);
                selector = Selector.open();
                SelectionKey key = channel.register(selector, 0);
                long deadline = deadline(connectTimeout);
                if (!channel.connect(address)) {
                    while (!channel.finishConnect()) {
                        if (!await(selector, key, SelectionKey.OP_CONNECT, deadline)) {
                            throw new SocketTimeoutException(
                                    "epc-upd connect timeout " + connectTimeout.toMillis() + "ms");
                        }
                    }
                }
                return new Conn(channel, selector, key, readTimeout);
            } catch (IOException | RuntimeException e) {
                channel.close();
                if (selector != null) {
                    selector.close();
                }
                throw e;
            }
        }

        void writeLine(String text) throws IOException {
            if (text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0) {
                throw new IllegalArgumentException("protocol lines must not contain line breaks");
            }
            ByteBuffer out = ByteBuffer.wrap((text + "\n").getBytes(StandardCharsets.US_ASCII));
            long deadline = deadline(readTimeout);
            while (out.hasRemaining()) {
                if (channel.write(out) == 0 && !await(selector, key, SelectionKey.OP_WRITE, deadline)) {
                    throw new SocketTimeoutException("epc-upd write timeout");
                }
            }
        }

        /** One line; {@code timeout == null} waits forever (WATCH pushes). */
        String readLine(Duration timeout) throws IOException {
            long deadline = timeout == null ? Long.MAX_VALUE : deadline(timeout);
            while (true) {
                int newline = line.indexOf("\n");
                if (newline >= 0) {
                    String out = line.substring(0, newline);
                    line.delete(0, newline + 1);
                    return out;
                }
                buffer.clear();
                int read = channel.read(buffer);
                if (read < 0) {
                    throw new EOFException("epc-upd closed the connection");
                }
                if (read > 0) {
                    buffer.flip();
                    byte[] bytes = new byte[buffer.remaining()];
                    buffer.get(bytes);
                    line.append(new String(bytes, StandardCharsets.US_ASCII));
                    continue;
                }
                if (!await(selector, key, SelectionKey.OP_READ, deadline)) {
                    throw new SocketTimeoutException(
                            "epc-upd read timeout " + readTimeout.toMillis() + "ms");
                }
            }
        }

        private static boolean await(Selector selector, SelectionKey key, int op, long deadlineNanos)
                throws IOException {
            long remaining = deadlineNanos == Long.MAX_VALUE
                    ? 0L
                    : deadlineNanos - System.nanoTime();
            if (deadlineNanos != Long.MAX_VALUE && remaining <= 0) {
                return false;
            }
            if (key.interestOps() != op) {
                key.interestOps(op);
            }
            int selected;
            try {
                selected = deadlineNanos == Long.MAX_VALUE
                        ? selector.select()
                        : selector.select(Math.max(1L,
                                TimeUnit.NANOSECONDS.toMillis(remaining + 999_999L)));
                selector.selectedKeys().clear();
            } catch (ClosedSelectorException e) {
                throw new IOException("epc-upd connection closed", e);
            } finally {
                if (key.isValid()) {
                    key.interestOps(0);
                }
            }
            return selected > 0;
        }

        private static long deadline(Duration timeout) {
            return System.nanoTime() + timeout.toNanos();
        }

        void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                channel.close();
            } catch (IOException e) {
                LOG.debug("epc-upd channel close: {}", e.toString());
            }
            try {
                selector.close();
            } catch (IOException e) {
                LOG.debug("epc-upd selector close: {}", e.toString());
            }
        }
    }
}
