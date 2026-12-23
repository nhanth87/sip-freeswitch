package et.elisa.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** w11 finding 1 + S16 in the template renderer. */
class AdminPageRendererRootTest {

    @Test
    void theRelativeFallbackIsNormalizedSoTemplatesRender() {
        // Maven runs tests with basedir = elisa/, so app/html is only at ../app/html.
        assumeTrue(!Files.isDirectory(Path.of("app/html"))
                && Files.isDirectory(Path.of("../app/html")));
        AdminPageRenderer pages = new AdminPageRenderer();
        pages.configuredRoot = Optional.empty();
        String html = pages.page("login.html", Map.of());
        assertFalse(html.isEmpty(), "the ../app/html fallback must resolve, not fail startsWith");
        assertTrue(html.contains("ELISA"));
    }

    @Test
    void aSymlinkedTemplateOutsideTheRootIsNotRead(@TempDir Path root,
                                                  @TempDir Path outside) throws IOException {
        Files.createDirectories(root.resolve("admin"));
        Files.writeString(root.resolve("admin/ok.html"), "<p>ok</p>");
        Path secret = Files.writeString(outside.resolve("secret.html"), "<p>secret</p>");
        Files.createSymbolicLink(root.resolve("admin/link.html"), secret);

        AdminPageRenderer pages = new AdminPageRenderer();
        pages.configuredRoot = Optional.of(root.toString());
        assertEquals("<p>ok</p>", pages.page("ok.html", Map.of()));
        assertEquals("", pages.page("link.html", Map.of()), "a symlink out of the root must not be read");
    }

    @Test
    void traversalAndMissingFilesStayEmpty(@TempDir Path root) {
        AdminPageRenderer pages = new AdminPageRenderer();
        pages.configuredRoot = Optional.of(root.toString());
        assertEquals("", pages.page("../application.properties", Map.of()));
        assertEquals("", pages.page("nope.html", Map.of()));
    }
}
