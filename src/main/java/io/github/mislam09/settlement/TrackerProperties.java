package io.github.mislam09.settlement;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param workers number of job threads in this process; zero leaves the work to other processes
 * @param lease   how long a crashed worker's job stays reserved before another worker takes it over
 */
@ConfigurationProperties("tracker")
public record TrackerProperties(String user, String password, int workers, Duration pollInterval, Duration lease) {
}
