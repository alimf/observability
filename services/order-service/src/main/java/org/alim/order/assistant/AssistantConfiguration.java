package org.alim.order.assistant;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Clock;

/**
 * Scheduling for the expired-conversation cleanup, and a clock tests can replace.
 */
@Configuration
@EnableScheduling
class AssistantConfiguration {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
