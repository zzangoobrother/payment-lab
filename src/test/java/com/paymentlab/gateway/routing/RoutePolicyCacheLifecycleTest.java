package com.paymentlab.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.shared.Channel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 실패하는 로더를 주입한 작은 컨텍스트로 캐시의 실제 진입점(초기화·refresh)을 검증한다. */
@ExtendWith(OutputCaptureExtension.class)
class RoutePolicyCacheLifecycleTest {

    /** 호출마다 공급자가 만든 스냅샷을 돌려주거나 예외를 던지는 로더. */
    static class StubLoader extends RoutePolicyLoader {
        final AtomicReference<Supplier<RoutePolicySnapshot>> behavior = new AtomicReference<>();

        StubLoader(Supplier<RoutePolicySnapshot> initial) {
            super(null, null);
            behavior.set(initial);
        }

        @Override
        public RoutePolicySnapshot load() {
            return behavior.get().get();
        }
    }

    @Configuration
    static class Config {
        static StubLoader loader;

        @Bean
        RoutePolicyLoader loader() {
            return loader;
        }

        @Bean
        RoutePolicyCache cache(RoutePolicyLoader loader) {
            return new RoutePolicyCache(loader);
        }
    }

    private static RoutePolicySnapshot snapshot(String version, String provider) {
        return new RoutePolicySnapshot(version, Map.of(new RoutePolicySnapshot.RuleKey("*", "*"), List.of(provider)));
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(Config.class);

    @Test
    void contextStartFailsWhenInitialLoadFails() {
        Config.loader = new StubLoader(() -> {
            throw new RoutePolicyLoader.PolicyValidationException("고정 사유");
        });

        runner.run(context -> assertThat(context).hasFailed());
    }

    @Test
    void refreshFailureKeepsSameSnapshotAndNextRefreshReplacesIt(CapturedOutput output) {
        Config.loader = new StubLoader(() -> snapshot("v1", "A"));

        runner.run((AssertableApplicationContext context) -> {
            RoutePolicyCache cache = context.getBean(RoutePolicyCache.class);
            RoutePolicySnapshot first = cache.current();
            Config.loader.behavior.set(() -> {
                throw new IllegalStateException("db-secret-marker SELECT * FROM x");
            });

            cache.refresh();

            assertThat(cache.current()).isSameAs(first);
            assertThat(output.getAll()).contains("keptVersion=v1").contains("IllegalStateException")
                    .doesNotContain("db-secret-marker");

            Config.loader.behavior.set(() -> snapshot("v2", "B"));
            cache.refresh();

            assertThat(cache.current().version()).isEqualTo("v2");
            assertThat(cache.current().providersFor("GENERAL", Channel.ONLINE)).containsExactly("B");
        });
    }
}
