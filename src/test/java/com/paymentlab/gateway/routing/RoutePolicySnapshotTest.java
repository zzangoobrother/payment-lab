package com.paymentlab.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.gateway.routing.RoutePolicySnapshot.RuleKey;
import com.paymentlab.shared.Channel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RoutePolicySnapshotTest {

    private static Map<RuleKey, List<String>> fullRules() {
        Map<RuleKey, List<String>> rules = new HashMap<>();
        rules.put(new RuleKey("PREMIUM", "ONLINE"), List.of("P1"));
        rules.put(new RuleKey("PREMIUM", "*"), List.of("P2"));
        rules.put(new RuleKey("*", "ONLINE"), List.of("P3"));
        rules.put(new RuleKey("*", "*"), List.of("P4"));
        return rules;
    }

    @Test
    void exactMatchWinsOverWildcards() {
        RoutePolicySnapshot snapshot = new RoutePolicySnapshot("v1", fullRules());

        assertThat(snapshot.providersFor("PREMIUM", Channel.ONLINE)).containsExactly("P1");
    }

    @Test
    void fallsBackInDocumentedOrder() {
        Map<RuleKey, List<String>> rules = fullRules();

        rules.remove(new RuleKey("PREMIUM", "ONLINE"));
        assertThat(new RoutePolicySnapshot("v1", rules).providersFor("PREMIUM", Channel.ONLINE)).containsExactly("P2");

        rules.remove(new RuleKey("PREMIUM", "*"));
        assertThat(new RoutePolicySnapshot("v1", rules).providersFor("PREMIUM", Channel.ONLINE)).containsExactly("P3");

        rules.remove(new RuleKey("*", "ONLINE"));
        assertThat(new RoutePolicySnapshot("v1", rules).providersFor("PREMIUM", Channel.ONLINE)).containsExactly("P4");
    }

    @Test
    void providersAreOrderedByPriority() {
        Map<RuleKey, List<String>> rules = Map.of(new RuleKey("*", "*"), List.of("B", "A", "C"));

        assertThat(new RoutePolicySnapshot("v1", rules).providersFor("GENERAL", Channel.POS))
                .containsExactly("B", "A", "C");
    }

    @Test
    void snapshotIsImmutable() {
        Map<RuleKey, List<String>> rules = new HashMap<>();
        List<String> providers = new ArrayList<>(List.of("A"));
        rules.put(new RuleKey("*", "*"), providers);
        RoutePolicySnapshot snapshot = new RoutePolicySnapshot("v1", rules);

        rules.put(new RuleKey("PREMIUM", "*"), List.of("B"));
        providers.add("B");

        assertThat(snapshot.providersFor("PREMIUM", Channel.ONLINE)).containsExactly("A");
        assertThat(snapshot.providersFor("GENERAL", Channel.ONLINE)).containsExactly("A");
    }
}
