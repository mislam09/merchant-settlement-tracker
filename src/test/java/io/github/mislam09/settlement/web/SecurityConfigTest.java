package io.github.mislam09.settlement.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mislam09.settlement.TrackerProperties;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

class SecurityConfigTest {

    @Test
    void acceptsALongPassphraseAndChecksAllOfIt() {
        String passphrase = "seventeen merchants counted their takings twice before the bank was open on Monday morning";
        SecurityConfig config = new SecurityConfig();
        PasswordEncoder encoder = config.passwordEncoder();
        String stored = config.users(new TrackerProperties("owner", passphrase, 1, Duration.ofSeconds(1), Duration.ofSeconds(60)), encoder)
                .loadUserByUsername("owner").getPassword();
        assertThat(encoder.matches(passphrase, stored)).isTrue();
        assertThat(encoder.matches(passphrase.replace("morning", "evening"), stored)).isFalse();
    }
}
