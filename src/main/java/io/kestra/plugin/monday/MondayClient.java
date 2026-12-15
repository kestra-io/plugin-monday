package io.kestra.plugin.monday;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.kestra.core.http.HttpRequest;
import io.kestra.core.http.HttpResponse;
import io.kestra.core.http.client.HttpClient;
import io.kestra.core.http.client.HttpClientResponseException;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.retrys.AbstractRetry;
import io.kestra.core.models.tasks.retrys.Exponential;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.JacksonMapper;
import io.kestra.core.utils.RetryUtils;
import org.slf4j.Logger;

import java.net.URI;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public class MondayClient implements AutoCloseable {
    private static final ObjectMapper MAPPER = JacksonMapper.ofJson();

    private final RunContext runContext;
    private final Logger logger;
    private final String apiUrl;
    private final String apiToken;
    private final String apiVersion;
    private final int maxRetries;
    private final Duration retryInterval;
    private final Duration retryMaxInterval;
    private final HttpConfiguration options;
    private HttpClient httpClient;

    public MondayClient(RunContext runContext, String apiUrl, String apiToken, String apiVersion,
                        int maxRetries, Duration retryInterval, Duration retryMaxInterval) {
        this(runContext, apiUrl, apiToken, apiVersion, maxRetries, retryInterval, retryMaxInterval, null);
    }

    public MondayClient(RunContext runContext, String apiUrl, String apiToken, String apiVersion,
                        int maxRetries, Duration retryInterval, Duration retryMaxInterval, HttpConfiguration options) {
        this.runContext = runContext;
        this.logger = runContext.logger();
        this.apiUrl = apiUrl;
        this.apiToken = apiToken;
        this.apiVersion = apiVersion;
        this.maxRetries = maxRetries;
        this.retryInterval = retryInterval;
        this.retryMaxInterval = retryMaxInterval;
        this.options = options;
    }

    public JsonNode execute(String query) throws Exception {
        return execute(query, null);
    }

    public JsonNode execute(String query, Map<String, Object> variables) throws Exception {
        var payload = MAPPER.createObjectNode();
        payload.put("query", query);
        if (variables != null && !variables.isEmpty()) {
            var filtered = new HashMap<String, Object>();
            for (var entry : variables.entrySet()) {
                if (entry.getValue() != null) {
                    filtered.put(entry.getKey(), entry.getValue());
                }
            }
            if (!filtered.isEmpty()) {
                payload.set("variables", MAPPER.valueToTree(filtered));
            }
        }
        var body = MAPPER.writeValueAsString(payload);

        var headers = new HashMap<String, List<String>>();
        headers.put("Authorization", List.of(apiToken));
        headers.put("Content-Type", List.of("application/json"));
        if (apiVersion != null && !apiVersion.isBlank()) {
            headers.put("API-Version", List.of(apiVersion));
        }

        var retryPolicy = effectiveRetryPolicy();

        try {
            // HttpConfiguration retries HTTP status codes (429) and transport failures.
            // Monday also signals COMPLEXITY_BUDGET_EXHAUSTED inside HTTP 200 GraphQL bodies,
            // which HttpConfiguration cannot inspect, so RetryUtils handles only that body-level case.
            return RetryUtils.<JsonNode, Exception>of(retryPolicy, logger).runRetryIf(
                t -> t instanceof RetryableMondayException,
                () -> doRequest(body, headers)
            );
        } catch (RetryableMondayException e) {
            throw new IllegalStateException(formatMondayError("RATE_LIMITED", "Monday request failed after retries", List.of()));
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            if (t instanceof RetryUtils.RetryFailed) {
                throw new IllegalStateException(formatMondayError("RATE_LIMITED", "Monday request failed after retries", List.of()));
            }
            throw new Exception(t);
        }
    }

    private JsonNode doRequest(String body, Map<String, List<String>> headers) throws Exception {
        var request = HttpRequest.builder()
            .uri(URI.create(apiUrl))
            .method("POST")
            .body(HttpRequest.StringRequestBody.builder()
                .content(body)
                .contentType("application/json")
                .build())
            .headers(HttpHeaders.of(headers, (a, b) -> true))
            .build();

        HttpResponse<String> response;
        try {
            response = httpClient().request(request, String.class);
        } catch (HttpClientResponseException e) {
            var errorResponse = e.getResponse();
            var status = errorResponse != null && errorResponse.getStatus() != null ? errorResponse.getStatus().getCode() : 0;
            if (status == 429) {
                throw new IllegalStateException(formatMondayError("RATE_LIMITED", "Monday request failed after retries", List.of()), e);
            }
            var bodyObj = errorResponse != null ? errorResponse.getBody() : null;
            var rawError = bodyObj instanceof byte[] bytes
                ? new String(bytes, StandardCharsets.UTF_8)
                : (bodyObj != null ? String.valueOf(bodyObj) : null);
            var errorTree = parseJsonSafely(rawError);
            throw buildException(errorTree);
        }

        var status = response.getStatus().getCode();
        var raw = response.getBody();
        var tree = parseJsonSafely(raw);
        var errorCode = tree.hasNonNull("error_code") ? tree.get("error_code").asText() : null;

        if ("COMPLEXITY_BUDGET_EXHAUSTED".equals(errorCode)) {
            logger.warn("Monday complexity budget exhausted, will retry");
            throw new RetryableMondayException();
        }

        if (status < 200 || status >= 300 || errorCode != null || hasErrors(tree)) {
            throw buildException(tree);
        }

        return tree.has("data") ? tree.get("data") : MAPPER.createObjectNode();
    }

    private JsonNode parseJsonSafely(String raw) {
        if (raw == null || raw.isEmpty()) {
            return MAPPER.createObjectNode();
        }
        try {
            return MAPPER.readTree(raw);
        } catch (Exception e) {
            var node = MAPPER.createObjectNode();
            node.put("error_message", raw);
            return node;
        }
    }

    private AbstractRetry effectiveRetryPolicy() {
        var defaults = HttpConfiguration.builder().build();
        if (this.options != null && !isUnsetRetry(this.options.getRetry(), defaults.getRetry())) {
            return this.options.getRetry();
        }
        return Exponential.builder()
            .delayFactor(2.0)
            .interval(retryInterval)
            .maxInterval(retryMaxInterval)
            .maxAttempts(maxRetries)
            .build();
    }

    private static boolean isUnsetRetry(AbstractRetry retry, AbstractRetry coreDefault) {
        if (retry == null) {
            return true;
        }
        return retry instanceof Exponential e && coreDefault instanceof Exponential d
            && Objects.equals(e.getInterval(), d.getInterval())
            && Objects.equals(e.getMaxInterval(), d.getMaxInterval())
            && Objects.equals(e.getDelayFactor(), d.getDelayFactor())
            && Objects.equals(e.getMaxAttempts(), d.getMaxAttempts());
    }

    HttpConfiguration effectiveHttpConfiguration() {
        var builder = this.options != null ? this.options.toBuilder() : HttpConfiguration.builder();
        builder.retry(effectiveRetryPolicy());
        if (this.options == null || this.options.getRetryOnStatusCodesByMethod() == null) {
            builder.retryOnStatusCodesByMethod(Property.ofValue(Map.of("POST", List.of(429))));
        }
        return builder.build();
    }

    private HttpClient httpClient() throws Exception {
        if (httpClient == null) {
            httpClient = HttpClient.builder()
                .runContext(runContext)
                .configuration(effectiveHttpConfiguration())
                .build();
        }
        return httpClient;
    }

    @Override
    public void close() throws Exception {
        if (httpClient != null) {
            httpClient.close();
            httpClient = null;
        }
    }

    private boolean hasErrors(JsonNode tree) {
        return tree.has("errors") && tree.get("errors").isArray() && !tree.get("errors").isEmpty();
    }

    private IllegalStateException buildException(JsonNode tree) {
        var errorCode = tree.hasNonNull("error_code") ? tree.get("error_code").asText() : null;
        var errorMessage = tree.hasNonNull("error_message") ? truncate(tree.get("error_message").asText(), 500) : null;
        var messages = new ArrayList<String>();
        if (tree.has("errors") && tree.get("errors").isArray()) {
            tree.get("errors").forEach(e -> {
                if (e.isObject() && e.hasNonNull("message")) {
                    messages.add(truncate(e.get("message").asText(), 500));
                } else if (e.isTextual()) {
                    messages.add(truncate(e.asText(), 500));
                }
            });
        }
        return new IllegalStateException(formatMondayError(errorCode, errorMessage, messages));
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static String formatMondayError(String code, String message, List<String> errors) {
        var sb = new StringBuilder("Monday API error");
        if (code != null) sb.append(" [").append(code).append("]");
        if (message != null) sb.append(": ").append(message);
        if (errors != null && !errors.isEmpty()) sb.append(" (").append(String.join("; ", errors)).append(")");
        return sb.toString();
    }

    static final class RetryableMondayException extends RuntimeException {
        RetryableMondayException() {
            super(null, null, true, false);
        }
    }
}
