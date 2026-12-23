package et.elisa.bootstrap;

import io.quarkus.flyway.FlywayConfigurationCustomizer;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.flywaydb.core.api.configuration.FluentConfiguration;

/**
 * Cold-start nodes migrate together; the losers must retry the PostgreSQL advisory
 * lock instead of failing to start ("Number of retries exceeded while attempting to
 * acquire PostgreSQL advisory lock", seen 2026-12-18 run B). quarkus-flyway 3.37.3
 * exposes no lock-retry property (and unknown properties are ignored here), so the
 * retry count is set on the Flyway configuration directly.
 */
@ApplicationScoped
public class FlywayLockRetryCustomizer implements FlywayConfigurationCustomizer {

    /** Flyway advisory-lock retries before startup fails (setting taken: 300). */
    @ConfigProperty(name = "sf.flyway.lock-retry-count", defaultValue = "300")
    int lockRetryCount = 300;

    @Override
    public void customize(FluentConfiguration config) {
        config.lockRetryCount(lockRetryCount);
    }
}
