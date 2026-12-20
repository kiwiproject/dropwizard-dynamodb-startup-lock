package org.kiwiproject.dynamodb.startuplock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import io.dropwizard.jackson.Jackson;
import io.dropwizard.util.Duration;
import org.junit.jupiter.api.Test;

class StartupLockConfigurationTest {

    @Test
    void ofTable_usesDefaults() {
        var config = StartupLockConfiguration.ofTable("locks");

        assertThat(config.tableName()).isEqualTo("locks");
        assertThat(config.hostname()).isNull();
        assertThat(config.maxWait()).isEqualTo(Duration.minutes(5));
        assertThat(config.lockKey()).startsWith("startup-").hasSizeGreaterThan("startup-".length());
    }

    @Test
    void lockKey_usesConfiguredHostname() {
        var config = new StartupLockConfiguration("locks", "host-1", Duration.seconds(10));

        assertThat(config.lockKey()).isEqualTo("startup-host-1");
    }

    @Test
    void rejectsBlankValues() {
        assertThatIllegalArgumentException().isThrownBy(() -> StartupLockConfiguration.ofTable(" "));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new StartupLockConfiguration("locks", " ", null));
    }

    @Test
    void deserializesFromYaml() throws Exception {
        var yaml = """
                tableName: locks
                hostname: host-2
                maxWait: 90 seconds
                """;

        var config = Jackson.newObjectMapper(new com.fasterxml.jackson.dataformat.yaml.YAMLFactory())
                .readValue(yaml, StartupLockConfiguration.class);

        assertThat(config).isEqualTo(new StartupLockConfiguration("locks", "host-2", Duration.seconds(90)));
    }

    @Test
    void deserializesWithDefaultsFromMinimalYaml() throws Exception {
        var config = Jackson.newObjectMapper(new com.fasterxml.jackson.dataformat.yaml.YAMLFactory())
                .readValue("tableName: locks", StartupLockConfiguration.class);

        assertThat(config.maxWait()).isEqualTo(StartupLockConfiguration.DEFAULT_MAX_WAIT);
    }
}
