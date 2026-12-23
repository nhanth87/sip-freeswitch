package et.epc.up.linux.app;

import com.microjainslee.core.MicroSleeConfiguration;
import com.microjainslee.core.MicroSleeContainer;
import et.epc.up.linux.HeapUrrDatastore;
import et.epc.up.linux.LinuxUrrRegistry;
import et.epc.up.linux.UpdClient;
import et.epc.up.linux.UpfN4Service;
import et.epc.up.linux.UpfSessionTable;
import java.nio.file.Path;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Standalone embedded mode for the user-plane control app. Starts the SLEE event router and
 * installs the UpfPfcpSbb application against the epc-upd daemon named by {@code EPC_UPD_SOCK}.
 * No PFCP RA is bound here (R&D main only): inbound N4 and Session Reports need the host wiring.
 */
public final class UpfMain {

    private static final Logger LOG = LogManager.getLogger(UpfMain.class);

    private UpfMain() {}

    public static void main(String[] args) throws Exception {
        MicroSleeConfiguration cfg = MicroSleeConfiguration.builder()
                .eventRouterBufferSize(4096)
                .sbbPoolMin(32)
                .sbbPoolMax(4096)
                .build();

        MicroSleeContainer container = new MicroSleeContainer(cfg);

        String socket = System.getenv().getOrDefault(UpdClient.ENV_SOCKET,
                UpdClient.DEFAULT_SOCKET.toString());
        UpdClient upd = new UpdClient(Path.of(socket));
        UpfN4Service n4 = new UpfN4Service(upd, new UpfSessionTable(),
                new LinuxUrrRegistry(new HeapUrrDatastore()));
        UpfApp app = new UpfApp();
        app.install(container, n4);

        container.start();
        n4.start();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            n4.close();
            container.stop();
            LOG.info("UpfMain stopped");
        }, "upf-shutdown"));

        LOG.info("epc-up-linux main started wired={} upd={} (R&D embedded mode, no PFCP transport)",
                app.wired(), socket);
        Thread.currentThread().join();
    }
}
