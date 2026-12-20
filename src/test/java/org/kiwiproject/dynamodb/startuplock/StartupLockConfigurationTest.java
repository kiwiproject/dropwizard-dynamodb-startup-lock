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
        assertThat(config.lockKey()).isNull();
        assertThat(config.maxWait()).isEqualTo(Duration.minutes(5));
        assertThat(config.enabled()).isTrue();
        assertThat(config.resolveLockKey()).startsWith("kiwi-startup-lock-").hasSizeGreaterThan("kiwi-startup-lock-".length());
    }

    @Test
    void resolveLockKey_usesConfiguredKeyVerbatim() {
        var config = new StartupLockConfiguration("locks", "functional-test-1", Duration.seconds(10), null);

        assertThat(config.resolveLockKey()).isEqualTo("functional-test-1");
    }

    @Test
    void lockKeyForHost_prefixesTheHost() {
        assertThat(StartupLockConfiguration.lockKeyForHost("10.1.2.3")).isEqualTo("kiwi-startup-lock-10.1.2.3");
    }

    @Test
    void lockKeyForHost_rejectsBlankHost() {
        assertThatIllegalArgumentException().isThrownBy(() -> StartupLockConfiguration.lockKeyForHost(" "));
        assertThatIllegalArgumentException().isThrownBy(() -> StartupLockConfiguration.lockKeyForHost(null));
    }

    @Test
    void resolveLockKey_defaultsToLockKeyForThisHost() throws Exception {
        var address = java.net.InetAddress.getLocalHost().getHostAddress();

        assertThat(StartupLockConfiguration.ofTable("locks").resolveLockKey())
                .isEqualTo(StartupLockConfiguration.lockKeyForHost(address));
    }

    @Test
    void rejectsBlankValues() {
        assertThatIllegalArgumentException().isThrownBy(() -> StartupLockConfiguration.ofTable(" "));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new StartupLockConfiguration("locks", " ", null, null));
    }

    @Test
    void disabled_needsNoTable() {
        var config = StartupLockConfiguration.disabled();

        assertThat(config.enabled()).isFalse();
        assertThat(config.tableName()).isNull();
    }

    @Test
    void enabledByDefault_requiresATable() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new StartupLockConfiguration(null, null, null, null));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new StartupLockConfiguration(null, null, null, true));
    }

    @Test
    void deserializesDisabledFromYamlWithoutATable() throws Exception {
        var config = Jackson.newObjectMapper(new com.fasterxml.jackson.dataformat.yaml.YAMLFactory())
                .readValue("enabled: false", StartupLockConfiguration.class);

        assertThat(config.enabled()).isFalse();
    }

    @Test
    void yamlWithoutATableWhenEnabled_isReportedAsAJsonMappingError() {
        var mapper = Jackson.newObjectMapper(new com.fasterxml.jackson.dataformat.yaml.YAMLFactory());

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> mapper.readValue("maxWait: 10 seconds", StartupLockConfiguration.class))
                .isInstanceOf(com.fasterxml.jackson.databind.JsonMappingException.class)
                .hasMessageContaining("tableName must not be blank");
    }

    @Test
    void deserializesFromYaml() throws Exception {
        var yaml = """
                tableName: locks
                lockKey: my-key
                maxWait: 90 seconds
                """;

        var config = Jackson.newObjectMapper(new com.fasterxml.jackson.dataformat.yaml.YAMLFactory())
                .readValue(yaml, StartupLockConfiguration.class);

        assertThat(config).isEqualTo(new StartupLockConfiguration("locks", "my-key", Duration.seconds(90), true));
    }

    @Test
    void deserializesWithDefaultsFromMinimalYaml() throws Exception {
        var config = Jackson.newObjectMapper(new com.fasterxml.jackson.dataformat.yaml.YAMLFactory())
                .readValue("tableName: locks", StartupLockConfiguration.class);

        assertThat(config.maxWait()).isEqualTo(StartupLockConfiguration.DEFAULT_MAX_WAIT);
    }
}
