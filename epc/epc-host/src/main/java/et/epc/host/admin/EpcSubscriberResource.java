package et.epc.host.admin;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Map;

/**
 * Subscriber administration API (HSS data of TS 23.008 / S6a of TS 29.272).
 *
 * <ul>
 *   <li>{@code GET    /epc/admin/subscribers}            - paged list, {@code ?q=} IMSI/MSISDN/IMPU</li>
 *   <li>{@code POST   /epc/admin/subscribers}            - create (409 when the IMSI exists)</li>
 *   <li>{@code GET    /epc/admin/subscribers/{imsi}}     - get one</li>
 *   <li>{@code PUT    /epc/admin/subscribers/{imsi}}     - update (404 when unknown)</li>
 *   <li>{@code POST   /epc/admin/subscribers/{imsi}/suspend} - suspend (CLR + RTR)</li>
 *   <li>{@code POST   /epc/admin/subscribers/{imsi}/resume}  - resume (IDR + PPR)</li>
 *   <li>{@code DELETE /epc/admin/subscribers/{imsi}}     - delete (CLR + RTR)</li>
 *   <li>{@code POST   /epc/admin/subscribers/{imsi}/sim} - change SIM</li>
 *   <li>{@code PUT    /epc/admin/subscribers/{imsi}/apn/{apn}} - APN profile upsert</li>
 *   <li>{@code DELETE /epc/admin/subscribers/{imsi}/apn/{apn}} - APN profile delete</li>
 *   <li>{@code PUT    /epc/admin/subscribers/{imsi}/ims} - IMPI / IMPUs / iFC</li>
 *   <li>{@code GET    /epc/admin/subscribers/{imsi}/registration} - MME + IMPU state</li>
 * </ul>
 *
 * <p>All paths are guarded by {@link EpcAdminAuthFilter}; Ki/OPc are write-only.</p>
 */
@Path("/epc/admin/subscribers")
public class EpcSubscriberResource {

    @Inject
    EpcAdminService admin;

    @GET
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> list(@QueryParam("limit") Integer limit,
                                    @QueryParam("offset") Integer offset,
                                    @QueryParam("q") String q) {
        return admin.listSubscribers(limit, offset, q);
    }

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response create(String body) {
        return Response.status(Response.Status.CREATED)
                .entity(admin.create(body))
                .type(MediaType.APPLICATION_JSON_TYPE)
                .build();
    }

    @GET
    @Path("{imsi}")
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> get(@PathParam("imsi") String imsi) {
        return admin.getSubscriber(imsi);
    }

    @PUT
    @Path("{imsi}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> update(@PathParam("imsi") String imsi, String body) {
        return admin.update(imsi, body);
    }

    @POST
    @Path("{imsi}/suspend")
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> suspend(@PathParam("imsi") String imsi) {
        return admin.suspend(imsi);
    }

    @POST
    @Path("{imsi}/resume")
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> resume(@PathParam("imsi") String imsi) {
        return admin.resume(imsi);
    }

    @DELETE
    @Path("{imsi}")
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> delete(@PathParam("imsi") String imsi) {
        return admin.delete(imsi);
    }

    @POST
    @Path("{imsi}/sim")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> changeSim(@PathParam("imsi") String imsi, String body) {
        return admin.changeSim(imsi, body);
    }

    @PUT
    @Path("{imsi}/apn/{apn}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> upsertApn(@PathParam("imsi") String imsi,
                                         @PathParam("apn") String apn, String body) {
        return admin.upsertApnProfile(imsi, apn, body);
    }

    @DELETE
    @Path("{imsi}/apn/{apn}")
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> deleteApn(@PathParam("imsi") String imsi,
                                         @PathParam("apn") String apn) {
        return admin.deleteApnProfile(imsi, apn);
    }

    @PUT
    @Path("{imsi}/ims")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> setIms(@PathParam("imsi") String imsi, String body) {
        return admin.setImsIdentity(imsi, body);
    }

    @GET
    @Path("{imsi}/registration")
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> registration(@PathParam("imsi") String imsi) {
        return admin.registrationState(imsi);
    }
}
