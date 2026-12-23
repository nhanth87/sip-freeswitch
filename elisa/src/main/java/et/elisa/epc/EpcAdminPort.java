package et.elisa.epc;

import java.util.List;

/**
 * The EPC management calls the console needs. The production implementation is
 * {@link EpcAdminClient}; tests drive the console routes with a fake port.
 */
public interface EpcAdminPort {

    /** Configured nodes in configuration order. */
    List<EpcNode> nodes();

    /** Node by name, case-insensitive; {@code null} when not configured. */
    EpcNode node(String name);

    /** Entries of {@code sf.epc.nodes} that were ignored, with the reason. */
    List<String> configErrors();

    /** Authenticated GET on one node. */
    EpcResponse get(EpcNode node, String path, String actor);

    /** GET without the admin key: only {@code /epc/status} is open. */
    EpcResponse getAnonymous(EpcNode node, String path);

    /** Authenticated write ({@code POST}, {@code PUT}, {@code DELETE}). */
    EpcResponse send(EpcNode node, String method, String path, String body,
                     String contentType, String actor);
}
