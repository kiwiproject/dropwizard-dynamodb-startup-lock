package org.kiwiproject.dynamodb.startuplock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.junit.jupiter.api.Assertions.assertAll;

import io.dropwizard.jackson.Jackson;
import io.dropwizard.util.Duration;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;

class StartupLockConfigurationTest {

    @Test
    void ofTable_usesDefaults() {
        assumeThisHostHasARealAddress();
        var config = StartupLockConfiguration.ofTable("locks");

        assertAll(
                () -> assertThat(config.tableName()).isEqualTo("locks"),
                () -> assertThat(config.lockKey()).isNull(),
                () -> assertThat(config.maxWait()).isEqualTo(Duration.minutes(5)),
                () -> assertThat(config.enabled()).isTrue(),
                () -> assertThat(config.resolveLockKey()).startsWith("kiwi-startup-lock-")
                        .hasSizeGreaterThan("kiwi-startup-lock-".length())
        );
    }

    @Test
    void ofDefaults_hasNoTable_andTheDefaultForEverythingElse() {
        var config = StartupLockConfiguration.ofDefaults();

        assertAll(
                () -> assertThat(config.tableName()).isNull(),
                () -> assertThat(config.hasTableName()).isFalse(),
                () -> assertThat(config.lockKey()).isNull(),
                () -> assertThat(config.maxWait()).isEqualTo(StartupLockConfiguration.DEFAULT_MAX_WAIT),
                () -> assertThat(config.enabled()).isTrue()
        );
    }

    @Test
    void ofDefaults_getsATable_fromWithTableNameIfMissing() {
        var config = StartupLockConfiguration.ofDefaults().withTableNameIfMissing("default-table");

        assertAll(
                () -> assertThat(config.tableName()).isEqualTo("default-table"),
                () -> assertThat(config.maxWait()).isEqualTo(StartupLockConfiguration.DEFAULT_MAX_WAIT),
                () -> assertThat(config.enabled()).isTrue()
        );
    }

    @Test
    void resolveLockKey_usesConfiguredKeyVerbatim() {
        var config = new StartupLockConfiguration("locks", "functional-test-1", Duration.seconds(10), null);

        assertThat(config.resolveLockKey()).isEqualTo("functional-test-1");
    }

    /** These tests resolve this machine's own address, which is loopback on some offline or misconfigured machines. */
    private static void assumeThisHostHasARealAddress() {
        try {
            var address = InetAddress.getLocalHost();
            Assumptions.assumeFalse(address.isLoopbackAddress() || address.isAnyLocalAddress());
        } catch (java.net.UnknownHostException e) {
            Assumptions.abort("This machine's host name cannot be resolved");
        }
    }

    @Test
    void hostAddressOf_usesARealAddress() throws Exception {
        var address = InetAddress.getByAddress(new byte[]{10, 1, 2, 3});

        assertThat(StartupLockConfiguration.hostAddressOf(address)).isEqualTo("10.1.2.3");
    }

    @Test
    void hostAddressOf_rejectsLoopbackAndWildcardAddresses() {
        assertThatIllegalStateException().isThrownBy(
                        () -> StartupLockConfiguration.hostAddressOf(InetAddress.getByAddress(new byte[]{127, 0, 1, 1})))
                .withMessageContaining("lockKey");
        assertThatIllegalStateException().isThrownBy(
                () -> StartupLockConfiguration.hostAddressOf(InetAddress.getLoopbackAddress()));
        assertThatIllegalStateException().isThrownBy(
                () -> StartupLockConfiguration.hostAddressOf(InetAddress.getByAddress(new byte[]{0, 0, 0, 0})));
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
        assumeThisHostHasARealAddress();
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

        assertAll(
                () -> assertThat(config.enabled()).isFalse(),
                () -> assertThat(config.tableName()).isNull()
        );
    }

    @Test
    void tableNameCanBeLeftOutAtParseTime_andDefaultedLater() throws Exception {
        var config = Jackson.newObjectMapper(new com.fasterxml.jackson.dataformat.yaml.YAMLFactory())
                .readValue("maxWait: 10 seconds", StartupLockConfiguration.class);

        assertAll(
                () -> assertThat(config.enabled()).isTrue(),
                () -> assertThat(config.hasTableName()).isFalse()
        );

        var withDefault = config.withTableNameIfMissing("locks-dev");
        assertAll(
                () -> assertThat(withDefault.tableName()).isEqualTo("locks-dev"),
                () -> assertThat(withDefault.maxWait()).isEqualTo(Duration.seconds(10))
        );
    }

    @Test
    void withTableNameIfMissing_fillsNullAndBlank_butKeepsAnExistingTable() {
        assertAll(
                () -> assertThat(StartupLockConfiguration.ofDefaults().withTableNameIfMissing("default").tableName())
                        .isEqualTo("default"),
                () -> assertThat(new StartupLockConfiguration(" ", null, null, null)
                        .withTableNameIfMissing("default").tableName())
                        .isEqualTo("default")
        );

        var configured = StartupLockConfiguration.ofTable("configured");
        assertThat(configured.withTableNameIfMissing("default")).isSameAs(configured);
    }

    @Test
    void withTableNameIfMissing_keepsTheOtherSettings() {
        var config = new StartupLockConfiguration(null, "my-key", Duration.seconds(7), false)
                .withTableNameIfMissing("default");

        assertThat(config).isEqualTo(new StartupLockConfiguration("default", "my-key", Duration.seconds(7), false));
    }

    @Test
    void withTableNameIfMissing_rejectsABlankDefault() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> StartupLockConfiguration.disabled().withTableNameIfMissing(" "));
    }

    @Test
    void deserializesDisabledFromYamlWithoutATable() throws Exception {
        var config = Jackson.newObjectMapper(new com.fasterxml.jackson.dataformat.yaml.YAMLFactory())
                .readValue("enabled: false", StartupLockConfiguration.class);

        assertThat(config.enabled()).isFalse();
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
