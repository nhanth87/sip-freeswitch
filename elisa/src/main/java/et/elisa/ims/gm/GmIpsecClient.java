package et.elisa.ims.gm;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;

/**
 * Client for the {@code gm-ipsecd} daemon (slice A): a versioned, newline-terminated
 * UTF-8 text protocol over a unix stream socket that programs the kernel xfrm SAD/SPD for
 * the two pairs of unidirectional Gm ESP SAs (TS 33.203 clause 6.2, TS_33.203.md:1462-1466).
 * The protocol is this project's internal design ({@code gm-ipsecd/README.md} §Protocol is
 * the contract, {@code gm-ipsecd/tests/e2e.py} its proof); it carries no 3GPP claim.
 *
 * <p>Key hygiene (the daemon's bar, {@code gm-ipsecd/README.md} §Key hygiene): keys are
 * accepted as octet arrays, written to the socket as hex, and the command buffer holding
 * the hex is overwritten immediately after the exchange. Keys are never logged, never
 * kept in a field, and never put into an exception message, a statistics value or a
 * {@code toString}. Every daemon reply is checked: an {@code ERR …}, a version mismatch
 * or a closed socket fails visibly with {@link GmIpsecException} — never silently.
 */
public final class GmIpsecClient implements AutoCloseable {

    /** {@code gm-ipsecd} protocol version 1 ({@code gm-ipsecd/README.md}). */
    public static final int VERSION = 1;
    private static final String HELLO = "HELLO " + VERSION;
    private static final String OK_VERSION = "OK version=" + VERSION;
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private final String socketPath;
    private SocketChannel channel;
    private BufferedReader reader;
    private Writer writer;

    public GmIpsecClient(String socketPath) {
        this.socketPath = socketPath;
    }

    /** Opens the socket and performs the {@code HELLO 1} handshake. Idempotent. */
    public synchronized void connect() {
        if (channel != null) {
            return;
        }
        if (socketPath == null || socketPath.isBlank()) {
            throw new GmIpsecException("no gm-ipsecd socket path configured");
        }
        try {
            channel = SocketChannel.open(StandardProtocolFamily.UNIX);
            channel.connect(UnixDomainSocketAddress.of(socketPath));
            Reader r = Channels.newReader(channel, StandardCharsets.UTF_8);
            reader = new BufferedReader(r);
            writer = new BufferedWriter(Channels.newWriter(channel, StandardCharsets.UTF_8));
        } catch (IOException e) {
            closeQuietly();
            throw new GmIpsecException("gm-ipsecd connect failed on " + socketPath, e);
        }
        write(HELLO);
        String line = readLine();
        if (!OK_VERSION.equals(line)) {
            closeQuietly();
            throw new GmIpsecException("gm-ipsecd handshake refused: " + line);
        }
    }

    /**
     * Installs one SA pair (two unidirectional SAs and their four policies,
     * TS 33.203 §6.2). {@code ck}/{@code ik} are the expanded ESP keys of Annex I, or
     * {@code null} for a {@code null} algorithm.
     */
    public synchronized void add(long pairId, String src, String dst, int lport, int rport,
                                 long spiIn, long spiOut, String ealg, String ialg,
                                 byte[] ck, byte[] ik) {
        exchange("ADD", pairId, src, dst, lport, rport, spiIn, spiOut, ealg, ialg, ck, ik,
                "OK pair=" + pairId);
    }

    /** Replaces an existing SA pair (re-registration, TS 33.203 §7.4). */
    public synchronized void update(long pairId, String src, String dst, int lport, int rport,
                                    long spiIn, long spiOut, String ealg, String ialg,
                                    byte[] ck, byte[] ik) {
        exchange("UPD", pairId, src, dst, lport, rport, spiIn, spiOut, ealg, ialg, ck, ik,
                "OK pair=" + pairId);
    }

    /** Deletes one SA pair by id (de-registration / expiry, TS 33.203 §7.4). */
    public synchronized void del(long pairId) {
        exchange("DEL", pairId, null, null, 0, 0, 0, 0, null, null, null, null, "OK");
    }

    private void exchange(String verb, long pairId, String src, String dst, int lport,
                          int rport, long spiIn, long spiOut, String ealg, String ialg,
                          byte[] ck, byte[] ik, String expected) {
        connect();
        StringBuilder cmd = new StringBuilder(verb).append(" pair=").append(pairId);
        if (src != null) {
            cmd.append(" src=").append(src)
                    .append(" dst=").append(dst)
                    .append(" lport=").append(lport)
                    .append(" rport=").append(rport)
                    .append(" spi_in=").append(spiIn)
                    .append(" spi_out=").append(spiOut)
                    .append(" ealg=").append(ealg)
                    .append(" ialg=").append(ialg);
            if (ck != null && ck.length > 0) {
                cmd.append(" ck=");
                appendHex(cmd, ck);
            }
            if (ik != null && ik.length > 0) {
                cmd.append(" ik=");
                appendHex(cmd, ik);
            }
        }
        try {
            write(cmd);
            String line = readLine();
            if (line != null && line.startsWith("ERR ")) {
                // The daemon's ERR text carries no key bytes (gm-ipsecd key hygiene).
                throw new GmIpsecException("gm-ipsecd refused: " + line);
            }
            if (!expected.equals(line)) {
                throw new GmIpsecException("gm-ipsecd unexpected reply: " + line);
            }
        } finally {
            wipe(cmd);
        }
    }

    private void write(CharSequence text) {
        try {
            writer.write(text.toString());
            writer.write('\n');
            writer.flush();
        } catch (IOException e) {
            closeQuietly();
            throw new GmIpsecException("gm-ipsecd write failed", e);
        }
    }

    private String readLine() {
        try {
            String line = reader.readLine();
            if (line == null) {
                closeQuietly();
                throw new GmIpsecException("gm-ipsecd closed the socket");
            }
            return line;
        } catch (IOException e) {
            closeQuietly();
            throw new GmIpsecException("gm-ipsecd read failed", e);
        }
    }

    private static void appendHex(StringBuilder sb, byte[] key) {
        for (byte b : key) {
            sb.append(HEX[(b >> 4) & 0xF]).append(HEX[b & 0xF]);
        }
    }

    /** Overwrites the command buffer (it may hold key hex) before it is discarded. */
    private static void wipe(StringBuilder sb) {
        for (int i = 0; i < sb.length(); i++) {
            sb.setCharAt(i, '\0');
        }
        sb.setLength(0);
    }

    @Override
    public synchronized void close() {
        closeQuietly();
    }

    private void closeQuietly() {
        try {
            if (channel != null) {
                channel.close();
            }
        } catch (IOException ignored) {
            // best effort: the link is being abandoned
        }
        channel = null;
        reader = null;
        writer = null;
    }

    /** A visible, never-silent failure of the gm-ipsecd control link. */
    public static final class GmIpsecException extends RuntimeException {
        public GmIpsecException(String message) {
            super(message);
        }

        public GmIpsecException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
