package io.github.yasaswinivardhireddy.marquee.common;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Configuration
public class ClockConfig {

    @Bean
    public MarqueeClock marqueeClock() {
        return new MarqueeClock();
    }

    /** With {@code marquee.clock=db}, every instance follows one offset stored in the database. */
    @Component
    @ConditionalOnProperty(name = "marquee.clock", havingValue = "db")
    public static class SharedClock {

        private final JdbcClient jdbc;
        private final MarqueeClock clock;

        public SharedClock(JdbcClient jdbc, MarqueeClock clock) {
            this.jdbc = jdbc;
            this.clock = clock;
        }

        @Scheduled(fixedDelay = 250)
        public void sync() {
            clock.setOffsetSeconds(jdbc.sql("select offset_seconds from sim_clock where id = 1").query(Long.class).single());
        }

        public long advance(long seconds) {
            long offset = jdbc.sql("update sim_clock set offset_seconds = offset_seconds + :s where id = 1 returning offset_seconds")
                    .param("s", seconds).query(Long.class).single();
            clock.setOffsetSeconds(offset);
            return offset;
        }
    }
}
