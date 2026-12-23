package et.elisa.ims.cx;

import java.io.Serializable;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

/**
 * Cx user profile carried by the SAA / PPR {@code User-Data} AVP (AVP 606, TS 29.228
 * Annex B): PrivateID, the PublicIdentities of each implicit registration set with
 * BarringIndication, the InitialFilterCriteria and the MSISDN.
 *
 * <p>TS 29.228 defines no MSISDN element; this profile reads it from the
 * {@code IMSSubscription/Extension/MSISDN} extension point the HSS fills.</p>
 *
 * <p>Immutable and {@link Serializable} so it can live in the Infinispan Cx profile
 * cache shared by every S-CSCF node.</p>
 */
public record CxUserData(
        String privateId,
        List<ServiceProfile> serviceProfiles,
        String msisdn,
        long updatedAtEpochMs) implements Serializable {

    private static final long serialVersionUID = 1L;

    /** One {@code PublicIdentity} (TS 29.228 §B.2.1). */
    public record PublicId(String identity, boolean barred) implements Serializable {
        private static final long serialVersionUID = 1L;

        public PublicId {
            identity = identity == null ? null : identity.trim();
        }
    }

    /** One {@code InitialFilterCriteria}. */
    public record Ifc(int priority, String serverName) implements Serializable {
        private static final long serialVersionUID = 1L;
    }

    /** One {@code ServiceProfile} (TS 29.228 §B.2): its PublicIdentities form an
     * implicit registration set (§6.5) and its iFC apply to them. */
    public record ServiceProfile(List<PublicId> publicIds, List<Ifc> ifcs) implements Serializable {
        private static final long serialVersionUID = 1L;

        public ServiceProfile {
            publicIds = publicIds == null ? List.of() : List.copyOf(publicIds);
            ifcs = ifcs == null ? List.of() : List.copyOf(ifcs);
        }
    }

    private static final Pattern QUOTED_SIP = Pattern.compile("\"(sip:[^\"]+)\"",
            Pattern.CASE_INSENSITIVE);

    public CxUserData {
        serviceProfiles = serviceProfiles == null ? List.of() : List.copyOf(serviceProfiles);
        msisdn = msisdn == null || msisdn.isBlank() ? null : msisdn.trim();
    }

    /** Convenience for a subscription with one ServiceProfile. */
    public CxUserData(String privateId, List<PublicId> publicIds, List<Ifc> ifcs,
                      String msisdn, long updatedAtEpochMs) {
        this(privateId, List.of(new ServiceProfile(publicIds, ifcs)), msisdn, updatedAtEpochMs);
    }

    /**
     * Parse the {@code IMSSubscription} XML. DTDs and external entities are refused
     * (XXE / billion laughs): only plain, self-contained XML is accepted.
     *
     * @throws IllegalArgumentException when the document is not a well-formed
     *         {@code IMSSubscription}
     */
    public static CxUserData parse(String xml) {
        if (xml == null || xml.isBlank()) {
            throw new IllegalArgumentException("empty Cx User-Data");
        }
        Document doc;
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setFeature("http://xml.org/sax/features/external-general-entities", false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            f.setXIncludeAware(false);
            f.setExpandEntityReferences(false);
            f.setNamespaceAware(false);
            DocumentBuilder b = f.newDocumentBuilder();
            doc = b.parse(new InputSource(new StringReader(xml.trim())));
        } catch (Exception ex) {
            throw new IllegalArgumentException("invalid Cx User-Data XML: " + ex.getMessage(), ex);
        }
        Element root = doc.getDocumentElement();
        if (root == null || !"IMSSubscription".equalsIgnoreCase(localName(root))) {
            throw new IllegalArgumentException("Cx User-Data root is not IMSSubscription");
        }
        String privateId = null;
        String msisdn = null;
        List<ServiceProfile> profiles = new ArrayList<>();
        for (Element child : children(root)) {
            switch (localName(child)) {
                case "PrivateID" -> privateId = text(child);
                case "MSISDN" -> msisdn = text(child);
                case "ServiceProfile" -> profiles.add(readServiceProfile(child));
                case "Extension" -> msisdn = firstNonNull(msisdn, extensionMsisdn(child));
                default -> { }
            }
        }
        CxUserData data = new CxUserData(privateId, profiles, msisdn, System.currentTimeMillis());
        if (data.impus().isEmpty()) {
            throw new IllegalArgumentException("Cx User-Data has no PublicIdentity");
        }
        return data;
    }

    /**
     * Profile for the HSS-lite (embedded mode): the subscriber row plus the iFC JSON
     * the admin UI stores. SIP URIs inside the JSON become ApplicationServer entries
     * in priority order; {@code {"skip":true}} yields no iFC.
     */
    public static CxUserData fromSubscriber(String impi, String impu, String msisdn, String ifcJson) {
        List<Ifc> ifcs = new ArrayList<>();
        int priority = 0;
        for (String as : asUris(ifcJson)) {
            ifcs.add(new Ifc(priority++, as));
        }
        List<PublicId> ids = impu == null || impu.isBlank()
                ? List.of() : List.of(new PublicId(impu, false));
        return new CxUserData(impi, List.of(new ServiceProfile(ids, ifcs)), msisdn,
                System.currentTimeMillis());
    }

    /** ApplicationServer SIP URIs in an iFC JSON, in document order. */
    public static List<String> asUris(String ifcJson) {
        if (ifcJson == null || ifcJson.isBlank()) {
            return List.of();
        }
        String lower = ifcJson.toLowerCase(Locale.ROOT);
        if (lower.contains("\"skip\"") && lower.contains("true")) {
            return List.of();
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        Matcher m = QUOTED_SIP.matcher(ifcJson);
        while (m.find()) {
            out.add(m.group(1));
        }
        return List.copyOf(out);
    }

    private static ServiceProfile readServiceProfile(Element sp) {
        List<PublicId> ids = new ArrayList<>();
        List<Ifc> ifcs = new ArrayList<>();
        for (Element child : children(sp)) {
            switch (localName(child)) {
                case "PublicIdentity" -> {
                    String identity = null;
                    boolean barred = false;
                    for (Element p : children(child)) {
                        switch (localName(p)) {
                            case "Identity" -> identity = text(p);
                            case "BarringIndication" -> barred = truthy(text(p));
                            default -> { }
                        }
                    }
                    if (identity != null && !identity.isBlank()) {
                        ids.add(new PublicId(identity, barred));
                    }
                }
                case "InitialFilterCriteria" -> {
                    int priority = 0;
                    String server = null;
                    for (Element p : children(child)) {
                        switch (localName(p)) {
                            case "Priority" -> priority = intOf(text(p), 0);
                            case "ApplicationServer" -> {
                                for (Element as : children(p)) {
                                    if ("ServerName".equals(localName(as))) {
                                        server = text(as);
                                    }
                                }
                            }
                            default -> { }
                        }
                    }
                    if (server != null && !server.isBlank()) {
                        ifcs.add(new Ifc(priority, server));
                    }
                }
                default -> { }
            }
        }
        ifcs.sort(Comparator.comparingInt(Ifc::priority));
        return new ServiceProfile(ids, ifcs);
    }

    private static String extensionMsisdn(Element extension) {
        for (Element child : children(extension)) {
            if ("MSISDN".equals(localName(child))) {
                return text(child);
            }
            String nested = extensionMsisdn(child);
            if (nested != null) {
                return nested;
            }
        }
        return null;
    }

    /** The profile as {@code IMSSubscription} XML (HSS-lite embedded mode). */
    public String toXml() {
        StringBuilder sb = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .append("<IMSSubscription>");
        if (privateId != null) {
            sb.append("<PrivateID>").append(esc(privateId)).append("</PrivateID>");
        }
        for (ServiceProfile sp : serviceProfiles) {
            sb.append("<ServiceProfile>");
            for (PublicId p : sp.publicIds()) {
                sb.append("<PublicIdentity>");
                if (p.barred()) {
                    sb.append("<BarringIndication>1</BarringIndication>");
                }
                sb.append("<Identity>").append(esc(p.identity())).append("</Identity>")
                        .append("</PublicIdentity>");
            }
            for (Ifc ifc : sp.ifcs()) {
                sb.append("<InitialFilterCriteria>")
                        .append("<Priority>").append(ifc.priority()).append("</Priority>")
                        .append("<ApplicationServer><ServerName>").append(esc(ifc.serverName()))
                        .append("</ServerName></ApplicationServer>")
                        .append("</InitialFilterCriteria>");
            }
            sb.append("</ServiceProfile>");
        }
        if (msisdn != null) {
            sb.append("<Extension><MSISDN>").append(esc(msisdn)).append("</MSISDN></Extension>");
        }
        return sb.append("</IMSSubscription>").toString();
    }

    /** Every IMPU of the subscription, across service profiles. */
    public List<String> impus() {
        List<String> out = new ArrayList<>();
        for (ServiceProfile sp : serviceProfiles) {
            for (PublicId p : sp.publicIds()) {
                out.add(p.identity());
            }
        }
        return List.copyOf(out);
    }

    public Optional<String> msisdnOpt() {
        return Optional.ofNullable(msisdn);
    }

    public String primaryImpu() {
        for (ServiceProfile sp : serviceProfiles) {
            for (PublicId p : sp.publicIds()) {
                if (!p.barred()) {
                    return p.identity();
                }
            }
        }
        List<String> all = impus();
        return all.isEmpty() ? null : all.getFirst();
    }

    public boolean knows(String identity) {
        return profileOf(identity) != null;
    }

    public boolean barred(String identity) {
        String key = normalize(identity);
        if (key == null) {
            return false;
        }
        for (ServiceProfile sp : serviceProfiles) {
            for (PublicId p : sp.publicIds()) {
                if (key.equals(normalize(p.identity()))) {
                    return p.barred();
                }
            }
        }
        return false;
    }

    /** Implicit registration set of {@code identity} (TS 29.228 §6.5), empty when unknown. */
    public List<String> implicitSet(String identity) {
        ServiceProfile sp = profileOf(identity);
        if (sp == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>(sp.publicIds().size());
        for (PublicId p : sp.publicIds()) {
            out.add(p.identity());
        }
        return List.copyOf(out);
    }

    /** iFC of every service profile as the JSON shape {@code IscAsRouter} reads. */
    public String ifcJson() {
        List<Ifc> all = new ArrayList<>();
        for (ServiceProfile sp : serviceProfiles) {
            all.addAll(sp.ifcs());
        }
        return ifcJson(all);
    }

    /** iFC of the service profile that owns {@code identity}; no profile means no AS. */
    public String ifcJson(String identity) {
        ServiceProfile sp = profileOf(identity);
        return ifcJson(sp == null ? List.of() : sp.ifcs());
    }

    private static String ifcJson(List<Ifc> ifcs) {
        if (ifcs.isEmpty()) {
            return "{\"skip\":true}";
        }
        List<Ifc> sorted = new ArrayList<>(ifcs);
        sorted.sort(Comparator.comparingInt(Ifc::priority));
        StringBuilder sb = new StringBuilder("{\"as\":[");
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(jsonEsc(sorted.get(i).serverName())).append('"');
        }
        return sb.append("]}").toString();
    }

    private ServiceProfile profileOf(String identity) {
        String key = normalize(identity);
        if (key == null) {
            return null;
        }
        for (ServiceProfile sp : serviceProfiles) {
            for (PublicId p : sp.publicIds()) {
                if (key.equals(normalize(p.identity()))) {
                    return sp;
                }
            }
        }
        return null;
    }

    /**
     * Comparable SIP identity: angle brackets, header parameters and a missing
     * {@code sip:} scheme are removed, then compared case-insensitively.
     */
    public static String normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim();
        int lt = s.indexOf('<');
        int gt = lt < 0 ? -1 : s.indexOf('>', lt);
        if (lt >= 0 && gt > lt) {
            s = s.substring(lt + 1, gt);
        }
        int semi = s.indexOf(';');
        if (semi > 0) {
            s = s.substring(0, semi);
        }
        int q = s.indexOf('?');
        if (q > 0) {
            s = s.substring(0, q);
        }
        s = s.trim();
        if (!s.regionMatches(true, 0, "sip:", 0, 4) && !s.regionMatches(true, 0, "tel:", 0, 4)) {
            s = "sip:" + s;
        }
        return s.toLowerCase(Locale.ROOT);
    }

    private static List<Element> children(Element parent) {
        List<Element> out = new ArrayList<>();
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node n = nodes.item(i);
            if (n instanceof Element child) {
                out.add(child);
            }
        }
        return out;
    }

    private static String localName(Element e) {
        String n = e.getTagName();
        int colon = n.indexOf(':');
        return colon >= 0 ? n.substring(colon + 1) : n;
    }

    private static String text(Element e) {
        String t = e.getTextContent();
        return t == null ? null : t.trim();
    }

    private static boolean truthy(String v) {
        if (v == null) {
            return false;
        }
        String s = v.trim().toLowerCase(Locale.ROOT);
        return s.equals("1") || s.equals("true");
    }

    private static int intOf(String v, int def) {
        try {
            return v == null ? def : Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static String firstNonNull(String a, String b) {
        return a != null ? a : b;
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    private static String jsonEsc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
