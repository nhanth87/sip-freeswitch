package et.elisa.ims.gm;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * In-test stand-in for the {@code gm-ipsecd} daemon: binds a real unix stream socket and
 * answers each received command with a scripted response line. It is a test double of the
 * daemon's text protocol (this project's internal design, {@code gm-ipsecd/README.md}),
 * never a fake of a 3GPP behaviour. A {@code ERR VERSION} answer closes the connection,
 * as the real daemon does.
 */
public final class FakeGmIpsecd implements AutoCloseable {

    public interface Responder {
        /** Response line for a received command, or {@code null} to send nothing. */
        String respond(String command);
    }

    /** A responder of a healthy daemon: HELLO, ADD/UPD, DEL all succeed. */
    public static Responder healthy() {
        return command -> {
            if (command.startsWith("HELLO ")) {
                return "OK version=1";
            }
            if (command.startsWith("ADD ") || command.startsWith("UPD ")) {
                return "OK pair=" + field(command, "pair");
            }
            if (command.startsWith("DEL ")) {
                return "OK";
            }
            return "ERR SYNTAX unknown command";
        };
    }

    private final ServerSocketChannel server;
    private final Path socketPath;
    private final List<String> received = new CopyOnWriteArrayList<>();
    private final Thread thread;
    private volatile IOException error;

    public FakeGmIpsecd(Path socketPath, Responder responder) throws IOException {
        this.socketPath = socketPath;
        server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        server.bind(UnixDomainSocketAddress.of(socketPath));
        thread = new Thread(() -> serve(responder), "fake-gm-ipsecd");
        thread.setDaemon(true);
        thread.start();
    }

    static String field(String command, String name) {
        for (String part : command.split(" ")) {
            if (part.startsWith(name + "=")) {
                return part.substring(name.length() + 1);
            }
        }
        return "";
    }

    private void serve(Responder responder) {
        try (SocketChannel ch = server.accept()) {
            BufferedReader r = new BufferedReader(Channels.newReader(ch, StandardCharsets.UTF_8));
            PrintWriter w = new PrintWriter(Channels.newWriter(ch, StandardCharsets.UTF_8), false);
            String line;
            while ((line = r.readLine()) != null) {
                received.add(line);
                String resp = responder.respond(line);
                if (resp != null) {
                    w.print(resp);
                    w.print('\n');
                    w.flush();
                }
                if (resp != null && resp.startsWith("ERR VERSION")) {
                    return; // the real daemon closes after a version mismatch
                }
            }
        } catch (IOException e) {
            error = e;
        }
    }

    public List<String> received() {
        return received;
    }

    public IOException error() {
        return error;
    }

    @Override
    public void close() throws IOException {
        server.close();
        try {
            thread.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        Files.deleteIfExists(socketPath);
    }
}
