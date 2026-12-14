package com.arbiter.gateway;

import java.io.IOException;
import java.io.InputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

/** Shared HTTP mechanics for real providers: JSON posts, error mapping, and SSE line streams. */
abstract class HttpProviderSupport implements CompletionProvider {
    private static final int ERROR_SNIPPET_LIMIT = 300;

    protected final String name;
    protected final String baseUrl;
    protected final Duration timeout;
    protected final Duration streamIdleTimeout;
    protected final ObjectMapper json;
    private final HttpClient http;

    protected HttpProviderSupport(ArbiterProperties.Provider config, String defaultBaseUrl, ObjectMapper json) {
        this.name = config.getName();
        var url = config.getBaseUrl() == null || config.getBaseUrl().isBlank() ? defaultBaseUrl : config.getBaseUrl();
        this.baseUrl = stripTrailingSlash(url);
        this.timeout = config.getTimeout();
        this.streamIdleTimeout = config.getStreamIdleTimeout();
        this.json = json;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .proxy(ProxySelector.getDefault())
                .build();
    }

    @Override
    public String name() {
        return name;
    }

    protected abstract Map<String, String> headers();

    protected JsonNode postJson(String path, Object body) {
        var request = request(path, body);
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream stream = response.body()) {
                var bytes = stream.readAllBytes();
                if (response.statusCode() >= 400) {
                    throw ProviderException.fromStatus(name, response.statusCode(), snippet(bytes));
                }
                return json.readTree(bytes);
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw ProviderException.transport(name, error);
        } catch (IOException error) {
            throw ProviderException.transport(name, error);
        }
    }

    /** Cold flux of raw response lines; subscribes on a blocking-friendly scheduler. */
    protected Flux<String> postForLines(String path, Object body) {
        return Flux.<String, Stream<String>>using(
                () -> openLineStream(path, body),
                Flux::fromStream,
                Stream::close)
                .subscribeOn(Schedulers.boundedElastic())
                .timeout(streamIdleTimeout)
                .onErrorMap(error -> !(error instanceof ProviderException),
                        error -> ProviderException.transport(name, error));
    }

    private Stream<String> openLineStream(String path, Object body) {
        try {
            var response = http.send(request(path, body), HttpResponse.BodyHandlers.ofLines());
            if (response.statusCode() >= 400) {
                String text;
                try (var lines = response.body()) {
                    text = String.join("\n", lines.limit(20).toList());
                }
                throw ProviderException.fromStatus(name, response.statusCode(),
                        snippet(text.getBytes(StandardCharsets.UTF_8)));
            }
            return response.body();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw ProviderException.transport(name, error);
        } catch (IOException error) {
            throw ProviderException.transport(name, error);
        }
    }

    private HttpRequest request(String path, Object body) {
        byte[] payload;
        try {
            payload = json.writeValueAsBytes(body);
        } catch (IOException error) {
            throw new IllegalStateException("could not serialize provider request", error);
        }
        var builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload));
        headers().forEach(builder::header);
        return builder.build();
    }

    protected JsonNode parse(String data) {
        try {
            return json.readTree(data);
        } catch (IOException error) {
            throw new ProviderException(name, 0, true, name + " sent malformed stream data", error);
        }
    }

    protected static int intOrZero(JsonNode node) {
        return node == null || node.isMissingNode() || node.isNull() ? 0 : node.asInt();
    }

    private static String snippet(byte[] body) {
        var text = new String(body, StandardCharsets.UTF_8).replaceAll("\\s+", " ").trim();
        return text.length() <= ERROR_SNIPPET_LIMIT ? text : text.substring(0, ERROR_SNIPPET_LIMIT) + "...";
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
