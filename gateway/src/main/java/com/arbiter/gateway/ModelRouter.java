package com.arbiter.gateway;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Turns a request plus its classification into an ordered list of provider targets.
 *
 * <ul>
 *   <li>{@code model: "auto"} routes by complexity: small, medium, or large tier.
 *       {@code route_up} from the classifier bumps one tier, and
 *       {@code x_arbiter.min_quality_tier} sets a floor.</li>
 *   <li>{@code model: "small" | "medium" | "large"} selects that tier directly.</li>
 *   <li>{@code model: "provider/model"} pins one target with no routing or fallback.</li>
 * </ul>
 */
@Component
public class ModelRouter {
    public static final List<String> TIERS = List.of("small", "medium", "large");
    // Values from contracts/openapi.yaml x_arbiter.min_quality_tier.
    private static final Map<String, String> QUALITY_FLOORS = Map.of(
            "standard", "small", "high", "medium", "critical", "large");

    private final Map<String, List<Target>> tiers;
    private final ProviderRegistry registry;
    private final ArbiterProperties.Routing routing;

    public ModelRouter(ArbiterProperties properties, ProviderRegistry registry) {
        this.registry = registry;
        this.routing = properties.getRouting();
        if (routing.getMediumThreshold() > routing.getLargeThreshold()) {
            throw new IllegalStateException("routing.medium-threshold must not exceed routing.large-threshold");
        }
        this.tiers = buildTiers(properties.getTiers(), registry);
    }

    public RoutePlan plan(ChatCompletionRequest request, ClassificationResult classification) {
        var plan = unfiltered(request, classification);
        var reasons = new ArrayList<String>();
        var capable = new ArrayList<Target>();
        for (var target : plan.targets()) {
            var reason = registry.get(target.provider()).unsupported(request);
            if (reason.isPresent()) {
                reasons.add(reason.get());
            } else {
                capable.add(target);
            }
        }
        if (capable.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "no target in tier " + plan.tier() + " supports this request: " + String.join("; ", reasons));
        }
        return capable.size() == plan.targets().size() ? plan
                : new RoutePlan(plan.tier(), List.copyOf(capable), plan.escalated());
    }

    private RoutePlan unfiltered(ChatCompletionRequest request, ClassificationResult classification) {
        var model = request.model().trim();
        if ("auto".equals(model) || "arbiter/auto".equals(model)) {
            var tier = tierFor(classification, request.arbiter().minQualityTier());
            return new RoutePlan(tier, tiers.get(tier), classification.routeUp());
        }
        if (TIERS.contains(model)) {
            return new RoutePlan(model, tiers.get(model), false);
        }
        var slash = model.indexOf('/');
        if (slash > 0 && registry.contains(model.substring(0, slash))) {
            var target = new Target(model.substring(0, slash), model.substring(slash + 1));
            return new RoutePlan("pinned", List.of(target), false);
        }
        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "unknown model '" + model + "': use auto, small, medium, large, or provider/model with one of "
                        + registry.names());
    }

    /** Primary large-tier target: the "always use the premium model" cost baseline. */
    public Target baselineTarget() {
        return tiers.get("large").get(0);
    }

    String tierFor(ClassificationResult classification, String minQualityTier) {
        var complexity = classification.complexity();
        var index = complexity >= routing.getLargeThreshold() ? 2
                : complexity >= routing.getMediumThreshold() ? 1 : 0;
        if (classification.routeUp()) {
            index = Math.min(index + 1, 2);
        }
        if (minQualityTier != null) {
            var floor = QUALITY_FLOORS.get(minQualityTier);
            if (floor == null) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                        "invalid min_quality_tier: use standard, high, or critical");
            }
            index = Math.max(index, TIERS.indexOf(floor));
        }
        return TIERS.get(index);
    }

    private static Map<String, List<Target>> buildTiers(Map<String, List<String>> configured, ProviderRegistry registry) {
        for (var name : configured.keySet()) {
            if (!TIERS.contains(name)) {
                throw new IllegalStateException("unknown tier '" + name + "': tiers are " + TIERS);
            }
        }
        var result = new LinkedHashMap<String, List<Target>>();
        for (var tier : TIERS) {
            var specs = configured.get(tier);
            if (specs == null || specs.isEmpty()) {
                if (!configured.isEmpty()) {
                    throw new IllegalStateException("tier '" + tier + "' has no targets; configure all of " + TIERS);
                }
                // No tiers configured is only valid for the offline fake provider.
                if (!registry.contains(ProviderRegistry.FAKE_PROVIDER)) {
                    throw new IllegalStateException("arbiter.tiers must map small, medium and large "
                            + "to provider/model targets when real providers are configured");
                }
                specs = List.of(ProviderRegistry.FAKE_PROVIDER + "/fake-" + tier);
            }
            var targets = new ArrayList<Target>();
            for (var spec : specs) {
                var slash = spec.indexOf('/');
                if (slash <= 0 || slash == spec.length() - 1) {
                    throw new IllegalStateException("tier target must be provider/model: " + spec);
                }
                var provider = spec.substring(0, slash);
                if (!registry.contains(provider)) {
                    throw new IllegalStateException("tier '" + tier + "' references unknown provider: " + provider);
                }
                targets.add(new Target(provider, spec.substring(slash + 1)));
            }
            result.put(tier, List.copyOf(targets));
        }
        return Map.copyOf(result);
    }

    public record Target(String provider, String model) {
        @Override
        public String toString() {
            return provider + "/" + model;
        }
    }

    /**
     * @param maxTokens per-target output caps set by budget enforcement (empty when none)
     */
    public record RoutePlan(String tier, List<Target> targets, boolean escalated, Map<Target, Integer> maxTokens) {
        public RoutePlan {
            maxTokens = maxTokens == null ? Map.of() : Map.copyOf(maxTokens);
        }

        public RoutePlan(String tier, List<Target> targets, boolean escalated) {
            this(tier, targets, escalated, Map.of());
        }

        /** The request to send to one target, with any budget-imposed output cap applied. */
        public ChatCompletionRequest requestFor(Target target, ChatCompletionRequest request) {
            var cap = maxTokens.get(target);
            return cap == null ? request : request.withMaxTokens(cap);
        }
    }
}
