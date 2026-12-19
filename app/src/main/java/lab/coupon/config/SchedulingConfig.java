package lab.coupon.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** IssuePersister 의 주기적 flush(@Scheduled)를 켠다. */
@Configuration
@EnableScheduling
public class SchedulingConfig {
}
