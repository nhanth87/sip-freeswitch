package et.elisa.ivr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.elisa.admin.FsConfService;
import et.elisa.esl.EslClient;
import et.elisa.persist.SfIvrMenu;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S10.1: the Publish action must report the real outcome. A failed
 * {@code reloadxml} is not success, and a disabled export published nothing.
 */
class IvrPublishServiceTest {

    @TempDir
    Path confRoot;

    private IvrPublishService service(String reloadAnswer) {
        // W32: the conf editor only writes into a real FreeSWITCH conf tree (S12).
        try {
            Files.createDirectories(confRoot.resolve("autoload_configs"));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        IvrPublishService svc = new IvrPublishService();
        svc.conf = new FsConfService(Optional.of(confRoot.toString()), "");
        svc.esl = new EslClient() {
            @Override
            public String api(String command) {
                return reloadAnswer;
            }
        };
        svc.exportEnabled = true;
        svc.confSubdir = "dialplan/elisa-ivr";
        return svc;
    }

    private static SfIvrMenu menu() {
        SfIvrMenu m = new SfIvrMenu();
        m.id = 1L;
        m.tenantId = "acme";
        m.name = "main";
        m.timeoutMs = 5000;
        m.enabled = true;
        return m;
    }

    @Test
    void successfulReloadIsSuccess() throws Exception {
        Map<String, Object> out = service("+OK reloaded").publish(menu(), List.of());
        assertEquals(true, out.get("ok"));
        assertTrue(String.valueOf(out.get("message")).contains("exported"));
        assertTrue(Files.exists(confRoot.resolve("dialplan/elisa-ivr/acme-main.xml")));
    }

    @Test
    void failedReloadIsNotSuccess() throws Exception {
        Map<String, Object> out = service("-ERR no such command").publish(menu(), List.of());
        assertEquals(false, out.get("ok"));
        assertTrue(String.valueOf(out.get("message")).contains("reloadxml failed"));
        assertEquals("-ERR no such command", out.get("reloadxml"));
        assertFalse(IvrPublishService.reloadOk(null));
        assertFalse(IvrPublishService.reloadOk("-ERR down"));
        assertTrue(IvrPublishService.reloadOk("+OK"));
    }

    @Test
    void disabledExportClaimsNoPublish() throws Exception {
        IvrPublishService svc = service("+OK");
        svc.exportEnabled = false;
        Map<String, Object> out = svc.publish(menu(), List.of());
        assertEquals(false, out.get("ok"));
        assertEquals(false, out.get("confExport"));
        assertFalse(Files.exists(confRoot.resolve("dialplan/elisa-ivr/acme-main.xml")));
    }
}
