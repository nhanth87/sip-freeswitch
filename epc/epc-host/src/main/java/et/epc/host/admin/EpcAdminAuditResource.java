package et.epc.host.admin;

import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.util.Map;

/**
 * {@code GET /epc/admin/audit} - paged audit log of admin writes, newest
 * first, guarded by {@link EpcAdminAuthFilter}.
 *
 * <p>Query: {@code ?limit=20&offset=0}. Response: {@code {items, limit, offset,
 * total}}; each item carries id, time, actor, action, target, result and the
 * redacted changed fields.</p>
 */
@Path("/epc/admin/audit")
public class EpcAdminAuditResource {

    @Inject
    EpcAdminAuditService audit;

    @GET
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> list(@QueryParam("limit") Integer limit,
                                    @QueryParam("offset") Integer offset) {
        return audit.list(limit, offset);
    }
}
