package et.epc.host.admin;

import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Named;

/**
 * Holds the optional {@code X-EPC-Actor} identity for the current request.
 * Populated by {@link EpcAdminAuthFilter} and read by the audit service so
 * every write records who issued it. Request-scoped: never leaks between
 * requests.
 */
@RequestScoped
@Named
public class EpcAdminActor {

    private String actor;

    public String actor() {
        return actor;
    }

    public void actor(String actor) {
        this.actor = actor == null ? "" : actor.trim();
    }
}
