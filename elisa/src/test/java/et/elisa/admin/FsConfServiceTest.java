package et.elisa.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S12/S16 on the conf editor: it only touches a real FreeSWITCH conf tree, and a
 * symlink inside it cannot lead read/write/list outside the jail.
 */
class FsConfServiceTest {

    @TempDir
    Path root;

    @TempDir
    Path outside;

    private FsConfService service() throws IOException {
        Files.createDirectories(root.resolve("autoload_configs"));
        return new FsConfService(Optional.of(root.toString()), "");
    }

    @Test
    void anOrdinaryConfTreeIsAccepted() throws IOException {
        FsConfService fs = service();
        assertTrue(fs.confRootIsFsTree());
        assertEquals(FsConfService.RootSource.CONFIGURED, fs.confRootSource());
        assertEquals("plain", fs.readFile(writeAndRead(fs, "sip_profiles/external.xml", "plain")));
    }

    @Test
    void aDirectoryThatIsNotAFsTreeIsRefusedVisibly() throws IOException {
        Path html = Files.createDirectories(root.resolve("html"));
        FsConfService fs = new FsConfService(Optional.of(html.toString()), "");
        assertTrue(!fs.confRootIsFsTree());
        IOException read = assertThrows(IOException.class, () -> fs.readFile("index.html"));
        assertTrue(read.getMessage().contains("Not a FreeSWITCH conf tree"), read.getMessage());
        IOException write = assertThrows(IOException.class, () -> fs.writeFile("index.html", "x"));
        assertTrue(write.getMessage().contains("Not a FreeSWITCH conf tree"));
        assertThrows(IOException.class, () -> fs.list(""));
        assertThrows(IOException.class, () -> fs.mkdir("new"));
    }

    @Test
    void aSymlinkToADirectoryOutsideTheJailIsRefused() throws IOException {
        FsConfService fs = service();
        Path secret = Files.writeString(outside.resolve("secret.xml"), "secret");
        Files.createSymbolicLink(root.resolve("escape"), outside);
        assertThrows(IOException.class, () -> fs.readFile("escape/secret.xml"));
        assertThrows(IOException.class, () -> fs.writeFile("escape/secret.xml", "overwritten"));
        assertThrows(IOException.class, () -> fs.mkdir("escape/newdir"));
        assertEquals("secret", Files.readString(secret), "the file outside the jail was not written");
    }

    @Test
    void aSymlinkedFileOutsideTheJailIsRefused() throws IOException {
        FsConfService fs = service();
        Path secret = Files.writeString(outside.resolve("secret.xml"), "secret");
        Files.createSymbolicLink(root.resolve("link.xml"), secret);
        assertThrows(IOException.class, () -> fs.readFile("link.xml"));
        assertThrows(IOException.class, () -> fs.writeFile("link.xml", "overwritten"));
        assertEquals("secret", Files.readString(secret));
    }

    @Test
    void aDanglingSymlinkIsRefusedRatherThanFollowedOnWrite() throws IOException {
        FsConfService fs = service();
        Path target = outside.resolve("created-later.xml");
        Files.createSymbolicLink(root.resolve("dangling.xml"), target);
        assertThrows(IOException.class, () -> fs.writeFile("dangling.xml", "payload"));
        assertTrue(!Files.exists(target), "write must not create the file outside the jail");
    }

    @Test
    void theJailStillRejectsLexicalEscapes() throws IOException {
        FsConfService fs = service();
        assertThrows(IOException.class, () -> fs.readFile("../outside.xml"));
        assertThrows(IOException.class, () -> fs.readFile("/etc/passwd"));
        assertThrows(IOException.class, () -> fs.readFile("a\\b.xml"));
    }

    @Test
    void listingNeverLeaksOutsideEntries() throws IOException {
        FsConfService fs = service();
        Files.writeString(root.resolve("autoload_configs/local.xml"), "<x/>");
        List<Map<String, String>> entries = fs.list("");
        assertTrue(entries.stream().anyMatch(e -> "autoload_configs".equals(e.get("name"))));
        assertTrue(entries.stream().noneMatch(e -> e.get("path").contains("..")));
    }

    private static String writeAndRead(FsConfService fs, String path, String content) throws IOException {
        fs.writeFile(path, content);
        return path;
    }
}
