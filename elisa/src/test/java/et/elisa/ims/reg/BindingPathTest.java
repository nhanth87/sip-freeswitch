package et.elisa.ims.reg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import org.junit.jupiter.api.Test;

/** RFC 3327 Path saved at registration → Route of a terminating INVITE (TS 24.229 §5.4.3.3 step 10 d). */
class BindingPathTest {

    @Test
    void pathValuesKeepOrderAndDoNotSplitInsideBrackets() {
        assertEquals(List.of("<sip:p1.ims.lab;lr>", "<sip:p2.ims.lab;lr;ob>"),
                BindingStore.pathValues("<sip:p1.ims.lab;lr>, <sip:p2.ims.lab;lr;ob>"));
        assertEquals(List.of("<sip:p1.ims.lab;lr?x=a,b>", "<sip:p2.ims.lab;lr>"),
                BindingStore.pathValues("<sip:p1.ims.lab;lr?x=a,b>,<sip:p2.ims.lab;lr>"));
        assertEquals(List.of("<sip:only.ims.lab;lr>"),
                BindingStore.pathValues("<sip:only.ims.lab;lr>"));
        assertEquals(List.of(), BindingStore.pathValues(null));
        assertEquals(List.of(), BindingStore.pathValues("   "));
    }

    /** RFC 3261 §7.3.1: a folded Path header field is one value list, not values with line breaks. */
    @Test
    void foldedPathHeaderIsUnfoldedBeforeSplitting() {
        assertEquals(List.of("<sip:p1.ims.lab;lr>", "<sip:p2.ims.lab;lr>"),
                BindingStore.pathValues("<sip:p1.ims.lab;lr>,\r\n <sip:p2.ims.lab;lr>"));
        assertEquals(List.of("<sip:p1.ims.lab;lr>", "<sip:p2.ims.lab;lr>"),
                BindingStore.pathValues("<sip:p1.ims.lab;lr>,\n\t<sip:p2.ims.lab;lr>"));
    }

    @Test
    void pathHopIsTheUriInsideTheBrackets() {
        assertEquals("sip:p1.ims.lab;lr", BindingStore.pathHop("<sip:p1.ims.lab;lr>"));
        assertEquals("sip:pcscf.ims.lab:5060;transport=tcp;lr",
                BindingStore.pathHop("<sip:pcscf.ims.lab:5060;transport=tcp;lr>"),
                "RFC 3261 §19.1.1: the transport parameter of the next hop is kept");
        assertNull(BindingStore.pathHop(""));
        assertNull(BindingStore.pathHop(null));
    }
}
