package org.evchargingplatform.shared.idempotency;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Installs the idempotency filter. Kept conditional so a deployment can turn the whole mechanism off
 * ({@code app.idempotency.enabled=false}) without the table or the filter being in the way; the
 * default is on.
 * <p>
 * The filter is deliberately not a {@code @Component}: Boot would then register it in the plain
 * servlet chain, where it would run before authentication and could not scope a key to a user.
 * {@code SecurityConfig} places it after Spring Security's authorization filter instead.
 */
@Configuration
@ConditionalOnProperty(name = "app.idempotency.enabled", havingValue = "true", matchIfMissing = true)
public class IdempotencyConfiguration {

    @Bean
    IdempotencyFilter idempotencyFilter(IdempotencyStore service, IdempotencyProperties properties,
                                        ObjectMapper objectMapper) {
        return new IdempotencyFilter(service, properties, objectMapper);
    }
}
