package org.alim.user.observability;

import org.springframework.stereotype.Component;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.LongCounter;

/**
 * Recorded through the OpenTelemetry metrics API; a Prometheus-compatible backend sees
 * {@code users_registered_total} and {@code users_logins_total{outcome="success|failure"}}.
 */
@Component
public class UserMetrics {

    private static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("outcome");

    private static final Attributes SUCCESS = Attributes.of(OUTCOME, "success");

    private static final Attributes FAILURE = Attributes.of(OUTCOME, "failure");

    private final LongCounter registered;

    private final LongCounter logins;

    public UserMetrics(OpenTelemetry openTelemetry) {

        var meter = openTelemetry.getMeter("org.alim.user");

        registered = meter.counterBuilder("users.registered")
                .setDescription("Number of users registered")
                .build();

        logins = meter.counterBuilder("users.logins")
                .setDescription("Login attempts by outcome")
                .build();

        // Create both series up front so the failure/success ratio is defined from the first scrape.
        logins.add(0, SUCCESS);
        logins.add(0, FAILURE);
    }

    public void userRegistered() {
        registered.add(1);
    }

    public void loginSucceeded() {
        logins.add(1, SUCCESS);
    }

    public void loginFailed() {
        logins.add(1, FAILURE);
    }
}
