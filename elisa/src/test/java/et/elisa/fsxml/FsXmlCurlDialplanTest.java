package et.elisa.fsxml;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** FreeSWITCH does nothing on its own: one dialplan extension that parks every call. */
class FsXmlCurlDialplanTest {

    @Test
    void oneExtensionParksEveryDestination() {
        String xml = new FsXmlCurlResource().dialplanXml();

        assertTrue(xml.contains("<extension name=\"elisa-park\">"), xml);
        assertTrue(xml.contains("expression=\"^.*$\""), "one extension for everything");
        assertTrue(xml.contains("absolute_codec_string=OPUS,G722,PCMA,PCMU"), "codec settings kept");
        assertTrue(xml.contains("bypass_media=false"));
        assertTrue(xml.contains("<action application=\"park\"/>"), "park, then the core decides");
        assertFalse(xml.contains("application=\"answer\""));
        assertFalse(xml.contains("application=\"bridge\""));
        assertFalse(xml.contains("playback"), "no static tone in the dialplan");
        assertTrue(xml.contains("park_timeout=10"), "default 10 s for a channel nobody handles");
    }

    @Test
    void parkTimeoutIsASetting() throws Exception {
        FsXmlCurlResource resource = new FsXmlCurlResource();
        var field = FsXmlCurlResource.class.getDeclaredField("parkTimeoutSeconds");
        field.setAccessible(true);
        field.setLong(resource, 3L);

        assertTrue(resource.dialplanXml().contains("park_timeout=3"));
    }
}
