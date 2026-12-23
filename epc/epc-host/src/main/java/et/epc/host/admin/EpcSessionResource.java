package et.epc.host.admin;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Map;

/**
 * Live EPC session administration (PDN connections held by the SGW-C / PGW-C session store).
 *
 * <ul>
 *   <li>{@code GET  /epc/admin/sessions} - paged list, {@code ?q=} IMSI/APN/session id,
 *       {@code ?role=sgw|pgw}</li>
 *   <li>{@code POST /epc/admin/sessions/disconnect} - body {@code {"sessionId":"..."}}: the
 *       PGW-initiated Delete Bearer procedure (TS 23.401 §5.4.4.1, TS 29.274 §7.2.9.2)</li>
 * </ul>
 *
 * <p>Both paths are guarded by {@link EpcAdminAuthFilter}. The session id contains the role prefix
 * and the IMSI/EBI separator ({@code pgw|001010000000001/5}), so it travels in the body, never as a
 * path segment.</p>
 */
@Path("/epc/admin/sessions")
public class EpcSessionResource {

    @Inject
    EpcSessionAdminService admin;

    @GET
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> list(@QueryParam("limit") Integer limit,
                                    @QueryParam("offset") Integer offset,
                                    @QueryParam("q") String q,
                                    @QueryParam("role") String role) {
        return admin.list(limit, offset, q, role);
    }

    @POST
    @Path("disconnect")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response disconnect(String body) {
        Map<String, Object> fields;
        try {
            fields = EpcAdminJson.parseObject(body);
        } catch (IllegalArgumentException e) {
            throw EpcAdminErrors.badRequest("body", e.getMessage());
        }
        Object raw = fields.get("sessionId");
        if (raw != null && !(raw instanceof String)) {
            throw EpcAdminErrors.badRequest("sessionId", "must be a string");
        }
        return Response.status(Response.Status.ACCEPTED)
                .entity(admin.disconnect((String) raw))
                .type(MediaType.APPLICATION_JSON_TYPE)
                .build();
    }
}
