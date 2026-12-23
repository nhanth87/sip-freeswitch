package et.elisa.admin;

import et.elisa.bootstrap.PeerReadiness;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Health surface. {@code /q/health} is liveness only (the process answers).
 * {@code /q/health/ready} additionally requires every configured Diameter peer
 * to have completed CER/CEA: a node whose peer association is still cold must
 * not be given traffic (docs/agents/p1-cold-start.md).
 */
@Path("/q/health")
public class HealthResource {

    private final PeerReadiness readiness;

    @Inject
    public HealthResource(PeerReadiness readiness) {
        this.readiness = readiness;
    }

    @GET
    @Produces(MediaType.APPLICATION_JSON)
    public Response health() {
        // S15: this answer only says the process is alive. Readiness (Diameter peers,
        // DB) is /q/health/ready; a down dependency must never look UP here.
        return Response.ok(Map.of(
                "status", "UP",
                "check", "liveness",
                "readiness", "/q/health/ready",
                "service", "elisa"
        )).build();
    }

    @GET
    @Path("/ready")
    @Produces(MediaType.APPLICATION_JSON)
    public Response ready() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("service", "elisa");
        String waiting = readiness == null ? null : readiness.waitingOn();
        if (waiting != null) {
            body.put("status", "DOWN");
            body.put("waiting", waiting);
            return Response.status(Response.Status.SERVICE_UNAVAILABLE).entity(body).build();
        }
        body.put("status", "UP");
        return Response.ok(body).build();
    }
}
