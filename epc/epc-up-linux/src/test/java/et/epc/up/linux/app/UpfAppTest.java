package et.epc.up.linux.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.core.MicroSleeConfiguration;
import com.microjainslee.core.MicroSleeContainer;
import et.epc.up.linux.HeapUrrDatastore;
import et.epc.up.linux.LinuxUrrRegistry;
import et.epc.up.linux.UpdClient;
import et.epc.up.linux.UpfN4Service;
import et.epc.up.linux.UpfSessionTable;
import et.epc.up.linux.sbbs.UpfPfcpSbb;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class UpfAppTest {

    private MicroSleeContainer container;
    private UpfN4Service n4;

    @AfterEach
    void tearDown() {
        if (n4 != null) {
            n4.close();
        }
        if (container != null && container.getState() == MicroSleeContainer.State.STARTED) {
            container.stop();
        }
    }

    @Test
    void installRegistersSbbTypeAndMapsPfcpEvent() {
        container = new MicroSleeContainer(MicroSleeConfiguration.builder()
                .eventRouterBufferSize(4096)
                .sbbPoolMin(32)
                .sbbPoolMax(4096)
                .build());
        n4 = new UpfN4Service(new UpdClient(Path.of("/tmp/upf-app-test.sock")),
                new UpfSessionTable(), new LinuxUrrRegistry(new HeapUrrDatastore()),
                Runnable::run, Duration.ZERO);

        UpfApp app = new UpfApp();
        app.install(container, n4);

        assertTrue(container.getSbbTypeRegistry().isRegistered(UpfPfcpSbb.class));
        assertEquals(UpfPfcpSbb.class, container.getSbbTypeRegistry().findTypeByName("UpfPfcpSbb"));
        assertTrue(app.wired().contains("SbbType:UpfPfcpSbb"));
        assertTrue(app.wired().contains("EventMapping:PfcpMessageEvent->UpfPfcpSbb"));
    }
}
