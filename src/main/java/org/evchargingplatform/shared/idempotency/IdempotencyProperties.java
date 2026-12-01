package org.evchargingplatform.shared.idempotency;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * @param enabled    whether the filter is installed at all
 * @param ttl        how long a completed key is replayable before the purge removes it
 * @param purgeMs    how often the purge runs
 * @param maxKeyLength longest key accepted; anything longer is a 400 rather than a truncated row
 */
@ConfigurationProperties(prefix = "app.idempotency")
public record IdempotencyProperties(boolean enabled, Duration ttl, long purgeMs, int maxKeyLength) {

    public IdempotencyProperties {
        ttl = ttl == null ? Duration.ofHours(24) : ttl;
        purgeMs = purgeMs <= 0 ? 3_600_000L : purgeMs;
        maxKeyLength = maxKeyLength <= 0 ? 255 : maxKeyLength;
    }
}
