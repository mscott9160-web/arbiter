package com.arbiter.gateway;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RoutingTest {
    private static final ClassificationResult SIMPLE = new ClassificationResult(0.10, "general", "t", false, false);
    private static final ClassificationResult MEDIUM = new ClassificationResult(0.40, "general", "t", false, false);
    private static final ClassificationResult HARD = new ClassificationResult(0.80, "general", "t", false, false);
    private static final ClassificationResult SIMPLE_ROUTE_UP = new ClassificationResult(0.10, "general", "t", true, true);

    @Test
    void routesAutoByComplexityWithEscalationAndQualityFloor() {
        var router = router(fakeProperties());

        assertThat(router.plan(request("auto", null), SIMPLE).tier()).isEqualTo("small");
        assertThat(router.plan(request("auto", null), MEDIUM).tier()).isEqualTo("medium");
        assertThat(router.plan(request("auto", null), HARD).tier()).isEqualTo("large");
        var escalated = router.plan(request("auto", null), SIMPLE_ROUTE_UP);
        assertThat(escalated.tier()).isEqualTo("medium");
        assertThat(escalated.escalated()).isTrue();
        assertThat(router.plan(request("auto", "critical"), SIMPLE).tier()).isEqualTo("large");
        assertThat(router.plan(request("auto", "standard"), MEDIUM).tier()).isEqualTo("medium");
    }

    @Test
    void supportsExplicitTiersAndPinnedTargets() {
        var router = router(fakeProperties());

        assertThat(router.plan(request("large", null), SIMPLE).targets())
                .containsExactly(new ModelRouter.Target("fake", "fake-large"));
        var pinned = router.plan(request("fake/some-exact-model", null), HARD);
        assertThat(pinned.tier()).isEqualTo("pinned");
        assertThat(pinned.targets()).containsExactly(new ModelRouter.Target("fake", "some-exact-model"));
    }

    @Test
    void rejectsUnknownModelsAndQualityTiers() {
        var router = router(fakeProperties());

        assertThatThrownBy(() -> router.plan(request("gpt-whatever", null), SIMPLE))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY));
        assertThatThrownBy(() -> router.plan(request("auto", "ultra"), SIMPLE))
                .isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void failsFastOnInvalidConfiguration() {
        var unknownType = new ArbiterProperties();
        unknownType.getProviders().add(provider("x", "bedrock"));
        assertThatThrownBy(() -> new ProviderRegistry(unknownType, new ObjectMapper()))
                .hasMessageContaining("unknown type");

        var realWithoutTiers = new ArbiterProperties();
        realWithoutTiers.getProviders().add(provider("local", "openai-compatible"));
        assertThatThrownBy(() -> router(realWithoutTiers)).hasMessageContaining("arbiter.tiers");

        var badReference = new ArbiterProperties();
        badReference.getProviders().add(provider("local", "openai-compatible"));
        badReference.setTiers(Map.of("small", List.of("missing/m"), "medium", List.of("local/m"),
                "large", List.of("local/m")));
        assertThatThrownBy(() -> router(badReference)).hasMessageContaining("unknown provider: missing");
    }

    @Test
    void fallsBackOnRetryableFailureOnly() {
        var primary = new ScriptedProvider("primary", new ProviderException("primary", 503, true, "down", null));
        var backup = new ScriptedProvider("backup", null);
        var service = service(primary, backup);
        var plan = new ModelRouter.RoutePlan("small", List.of(
                new ModelRouter.Target("primary", "m1"), new ModelRouter.Target("backup", "m2")), false);

        var result = service.complete(request("auto", null), plan);

        assertThat(result.target().provider()).isEqualTo("backup");
        assertThat(result.failedTargets()).containsExactly("primary/m1");

        var rejecting = new ScriptedProvider("primary", new ProviderException("primary", 400, false, "bad", null));
        var strict = service(rejecting, new ScriptedProvider("backup", null));
        assertThatThrownBy(() -> strict.complete(request("auto", null), plan))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThat(rejecting.calls).isEqualTo(1);
    }

    @Test
    void reportsBadGatewayWhenEveryTargetFails() {
        var down = new ProviderException("p", 500, true, "down", null);
        var service = service(new ScriptedProvider("primary", down), new ScriptedProvider("backup", down));
        var plan = new ModelRouter.RoutePlan("small", List.of(
                new ModelRouter.Target("primary", "m"), new ModelRouter.Target("backup", "m")), false);

        assertThatThrownBy(() -> service.complete(request("auto", null), plan))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
    }

    @Test
    void streamFallsBackBeforeFirstTokenAndRecordsChosenTarget() {
        var primary = new ScriptedProvider("primary", new ProviderException("primary", 429, true, "busy", null));
        var service = service(primary, new ScriptedProvider("backup", null));
        var plan = new ModelRouter.RoutePlan("small", List.of(
                new ModelRouter.Target("primary", "m1"), new ModelRouter.Target("backup", "m2")), false);
        var chosen = new AtomicReference<ModelRouter.Target>();

        var text = service.stream(request("auto", null), plan, chosen)
                .filter(CompletionProvider.StreamChunk::hasText)
                .map(CompletionProvider.StreamChunk::text)
                .collectList().block(Duration.ofSeconds(5));

        assertThat(text).containsExactly("from backup");
        assertThat(chosen.get()).isEqualTo(new ModelRouter.Target("backup", "m2"));
    }

    private static RoutedCompletionService service(CompletionProvider... providers) {
        var properties = new ArbiterProperties();
        for (var provider : providers) {
            properties.getProviders().add(provider(provider.name(), "fake"));
        }
        return new RoutedCompletionService(new ProviderRegistry(properties, new ObjectMapper()) {
            @Override
            public CompletionProvider get(String name) {
                for (var provider : providers) {
                    if (provider.name().equals(name)) {
                        return provider;
                    }
                }
                return null;
            }
        });
    }

    private static ModelRouter router(ArbiterProperties properties) {
        return new ModelRouter(properties, new ProviderRegistry(properties, new ObjectMapper()));
    }

    private static ArbiterProperties fakeProperties() {
        return new ArbiterProperties();
    }

    private static ArbiterProperties.Provider provider(String name, String type) {
        var provider = new ArbiterProperties.Provider();
        provider.setName(name);
        provider.setType(type);
        return provider;
    }

    private static ChatCompletionRequest request(String model, String minQualityTier) {
        return new ChatCompletionRequest(model, List.of(new ChatCompletionRequest.Message("user", "hello")), false,
                new ChatCompletionRequest.ArbiterOptions(null, minQualityTier, null, null), null, List.of());
    }

    private static final class ScriptedProvider implements CompletionProvider {
        private final String name;
        private final ProviderException failure;
        private int calls;

        ScriptedProvider(String name, ProviderException failure) {
            this.name = name;
            this.failure = failure;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public ProviderCompletion complete(ChatCompletionRequest request, String model) {
            calls++;
            if (failure != null) {
                throw failure;
            }
            return new ProviderCompletion(model, "from " + name, 1, 1, "stop");
        }

        @Override
        public Flux<StreamChunk> stream(ChatCompletionRequest request, String model) {
            calls++;
            return failure != null ? Flux.error(failure) : Flux.just(StreamChunk.text("from " + name));
        }
    }
}
