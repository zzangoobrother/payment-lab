package com.paymentlab.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.Channel;
import com.paymentlab.support.IntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class RoutePolicyCacheTest extends IntegrationTest {

    private static final String SEED_VERSION = "2026-12-20.1";
    private static final String TEST_VERSION = "test-v";

    @Autowired
    RoutePolicyCache cache;

    @Autowired
    RoutePolicyLoader loader;

    /** 정책 테이블은 공유 시드라서 테스트가 바꾼 것을 시드 상태로 되돌린다. */
    @AfterEach
    void restoreSeed() {
        jdbcTemplate.update("UPDATE route_policy_version SET active = FALSE WHERE version <> ?", SEED_VERSION);
        jdbcTemplate.update("UPDATE route_policy_version SET active = TRUE WHERE version = ?", SEED_VERSION);
        jdbcTemplate.update("DELETE FROM route_policy_rule WHERE version = ?", TEST_VERSION);
        jdbcTemplate.update("DELETE FROM route_policy_version WHERE version = ?", TEST_VERSION);
        // 시드 규칙을 통째로 지우고 다시 넣는다(테스트가 시드 규칙을 지울 수 있다)
        jdbcTemplate.update("DELETE FROM route_policy_rule WHERE version = ?", SEED_VERSION);
        jdbcTemplate.update("INSERT INTO route_policy_rule (version, card_group, channel, provider, priority) VALUES "
                + "(?, '*', '*', 'A', 1), (?, '*', '*', 'B', 2), (?, 'PREMIUM', '*', 'B', 1), (?, 'PREMIUM', '*', 'A', 2)",
                SEED_VERSION, SEED_VERSION, SEED_VERSION, SEED_VERSION);
        cache.reload();
    }

    private void insertVersion(String providerOfDefault, boolean withDefaultRule) {
        jdbcTemplate.update("INSERT INTO route_policy_version (version, active, created_at) VALUES (?, FALSE, NOW(6))", TEST_VERSION);
        if (withDefaultRule) {
            jdbcTemplate.update("INSERT INTO route_policy_rule (version, card_group, channel, provider, priority) VALUES (?, '*', '*', ?, 1)",
                    TEST_VERSION, providerOfDefault);
        }
        jdbcTemplate.update("UPDATE route_policy_version SET active = FALSE WHERE version = ?", SEED_VERSION);
        jdbcTemplate.update("UPDATE route_policy_version SET active = TRUE WHERE version = ?", TEST_VERSION);
    }

    @Test
    void loadsSeedPolicy() {
        assertThat(cache.current().version()).isEqualTo(SEED_VERSION);
        assertThat(cache.current().providersFor("GENERAL", Channel.ONLINE)).containsExactly("A", "B");
        assertThat(cache.current().providersFor("PREMIUM", Channel.ONLINE)).containsExactly("B", "A");
    }

    @Test
    void reloadSwitchesToNewActiveVersionAtomically() {
        insertVersion("B", true);

        cache.reload();

        assertThat(cache.current().version()).isEqualTo(TEST_VERSION);
        assertThat(cache.current().providersFor("PREMIUM", Channel.POS)).containsExactly("B");
    }

    @Test
    void refreshFailureKeepsPreviousSnapshot() {
        RoutePolicySnapshot before = cache.current();
        jdbcTemplate.update("DELETE FROM route_policy_rule WHERE version = ? AND card_group = '*' AND channel = '*'", SEED_VERSION);

        assertThatThrownBy(() -> cache.reload()).isInstanceOf(IllegalStateException.class);

        assertThat(cache.current()).isSameAs(before);
    }

    @Test
    void providerNamedPointIsRejected() {
        insertVersion("POINT", true);

        assertThatThrownBy(() -> loader.load())
                .isInstanceOf(RoutePolicyLoader.PolicyValidationException.class)
                .hasMessage("라우팅 정책 " + TEST_VERSION + ": 예약된 결제사 이름입니다");
    }

    @Test
    void startupFailsOnUnconfiguredProvider() {
        insertVersion("ZZ", true);

        assertThatThrownBy(() -> loader.load())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(TEST_VERSION)
                .hasMessageNotContaining("http");
    }

    @Test
    void startupFailsWithoutActiveVersionOrDefaultRule() {
        jdbcTemplate.update("UPDATE route_policy_version SET active = FALSE");
        assertThatThrownBy(() -> loader.load()).isInstanceOf(IllegalStateException.class);

        jdbcTemplate.update("UPDATE route_policy_version SET active = TRUE WHERE version = ?", SEED_VERSION);
        insertVersion("A", false);
        assertThatThrownBy(() -> loader.load()).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void providerValueIsNeverLeakedInMessageOrLog(CapturedOutput output) {
        RoutePolicySnapshot before = cache.current();
        insertVersion("bad-provider-mk", true);

        assertThatThrownBy(() -> loader.load())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(TEST_VERSION)
                .hasMessageNotContaining("bad-provider-mk");

        cache.refresh();

        assertThat(cache.current()).isSameAs(before);
        assertThat(output.getAll()).contains("keptVersion=" + SEED_VERSION).doesNotContain("bad-provider-mk");
    }

    @Test
    void blankActiveVersionIsRejectedAtLoadAndKeptOutOfCacheOnRefresh() {
        RoutePolicySnapshot before = cache.current();
        jdbcTemplate.update("INSERT INTO route_policy_version (version, active, created_at) VALUES (' ', FALSE, NOW(6))");
        jdbcTemplate.update("INSERT INTO route_policy_rule (version, card_group, channel, provider, priority) VALUES (' ', '*', '*', 'A', 1)");
        jdbcTemplate.update("UPDATE route_policy_version SET active = FALSE WHERE version = ?", SEED_VERSION);
        jdbcTemplate.update("UPDATE route_policy_version SET active = TRUE WHERE version = ' '");
        try {
            assertThatThrownBy(() -> loader.load()).isInstanceOf(IllegalStateException.class);

            cache.refresh();

            assertThat(cache.current()).isSameAs(before);
        } finally {
            jdbcTemplate.update("UPDATE route_policy_version SET active = FALSE WHERE version = ' '");
            jdbcTemplate.update("DELETE FROM route_policy_rule WHERE version = ' '");
            jdbcTemplate.update("DELETE FROM route_policy_version WHERE version = ' '");
        }
    }

    // --- 규칙 키(channel, card_group) 검증 ---

    private void insertVersionWithRules(String[]... rules) {
        jdbcTemplate.update("INSERT INTO route_policy_version (version, active, created_at) VALUES (?, FALSE, NOW(6))", TEST_VERSION);
        jdbcTemplate.update("INSERT INTO route_policy_rule (version, card_group, channel, provider, priority) VALUES (?, '*', '*', 'A', 1)",
                TEST_VERSION);
        for (String[] rule : rules) {
            jdbcTemplate.update("INSERT INTO route_policy_rule (version, card_group, channel, provider, priority) VALUES (?, ?, ?, ?, 1)",
                    TEST_VERSION, rule[0], rule[1], rule[2]);
        }
        jdbcTemplate.update("UPDATE route_policy_version SET active = FALSE WHERE version = ?", SEED_VERSION);
        jdbcTemplate.update("UPDATE route_policy_version SET active = TRUE WHERE version = ?", TEST_VERSION);
    }

    @Test
    void malformedRuleKeysAreRejectedAtLoadWithoutLeakingValues() {
        String[][] malformed = {{"PREMIUM", "online"}, {"premium", "*"}, {"PREMIUM", "KIOSK"}, {"VIP-2", "*"},
                {"PREMIUM", ""}, {"", "*"}};
        for (String[] key : malformed) {
            jdbcTemplate.update("DELETE FROM route_policy_rule WHERE version = ?", TEST_VERSION);
            jdbcTemplate.update("DELETE FROM route_policy_version WHERE version = ?", TEST_VERSION);
            insertVersionWithRules(new String[] {key[0], key[1], "B"});

            assertThatThrownBy(() -> loader.load()).as("rule=%s", String.join("/", key))
                    .isInstanceOf(RoutePolicyLoader.PolicyValidationException.class)
                    .hasMessageContaining(TEST_VERSION)
                    .hasMessageNotContaining("online").hasMessageNotContaining("premium")
                    .hasMessageNotContaining("KIOSK").hasMessageNotContaining("VIP-2");
        }
    }

    @Test
    void validCustomCardGroupAndChannelRulesLoad() {
        insertVersionWithRules(new String[] {"VIP_2", "ONLINE", "B"}, new String[] {"VIP_2", "*", "B"},
                new String[] {"*", "POS", "B"});

        RoutePolicySnapshot snapshot = loader.load();

        assertThat(snapshot.providersFor("VIP_2", Channel.ONLINE)).containsExactly("B");
        assertThat(snapshot.providersFor("GENERAL", Channel.POS)).containsExactly("B");
        assertThat(snapshot.providersFor("GENERAL", Channel.ONLINE)).containsExactly("A");
    }

    @Test
    void refreshWithMalformedRuleKeepsPreviousSnapshotAndRouting() {
        RoutePolicySnapshot before = cache.current();
        insertVersionWithRules(new String[] {"PREMIUM", "online", "A"}, new String[] {"premium", "*", "A"});

        cache.refresh();

        assertThat(cache.current()).isSameAs(before);
        assertThat(cache.current().version()).isEqualTo(SEED_VERSION);
        assertThat(cache.current().providersFor("PREMIUM", Channel.ONLINE)).containsExactly("B", "A");
    }
}
