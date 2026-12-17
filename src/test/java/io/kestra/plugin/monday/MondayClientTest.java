package io.kestra.plugin.monday;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.http.client.configurations.TimeoutConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.executions.LogEntry;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.retrys.Constant;
import io.kestra.core.queues.QueueFactoryInterface;
import io.kestra.core.queues.QueueInterface;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.TestsUtils;
import io.kestra.plugin.monday.users.GetMe;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.event.Level;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class MondayClientTest extends MondayWireMockTest {
    @Inject
    private RunContextFactory runContextFactory;

    @Inject
    @Named(QueueFactoryInterface.WORKERTASKLOG_NAMED)
    private QueueInterface<LogEntry> logQueue;

    @BeforeEach
    void setUp() {
        startWireMock();
    }

    @AfterEach
    void tearDown() {
        stopWireMock();
    }

    @Test
    void parsesSuccessfulData() throws Exception {
        stub("""
            { "data": { "me": { "id": "42", "name": "Ada" } }, "account_id": 1 }
            """);

        var runContext = runContextFactory.of();
        try (var client = new MondayClient(runContext, apiUrl(), "test-token", "2024-10", 3, Duration.ofMillis(50), Duration.ofMillis(200))) {
            var data = client.execute("query { me { id } }");
            assertThat(data.get("me").get("id").asText(), is("42"));
        }
    }

    @Test
    void translatesErrorCodeToException() throws Exception {
        stub("""
            { "data": null, "error_code": "InvalidUserId", "error_message": "bad id", "errors": [{"message": "missing"}] }
            """);

        var runContext = runContextFactory.of();
        try (var client = new MondayClient(runContext, apiUrl(), "test-token", "2024-10", 3, Duration.ofMillis(50), Duration.ofMillis(200))) {
            var ex = assertThrows(IllegalStateException.class, () -> client.execute("query { me { id } }"));
            assertThat(ex.getMessage(), containsString("InvalidUserId"));
            assertThat(ex.getMessage(), containsString("bad id"));
            assertThat(ex.getMessage(), containsString("missing"));
        }
    }

    @Test
    void sendsAuthAndVersionHeaders() throws Exception {
        stub("{ \"data\": { \"me\": { \"id\": \"1\" } } }");

        var runContext = runContextFactory.of();
        try (var client = new MondayClient(runContext, apiUrl(), "secret-token", "2024-07", 3, Duration.ofMillis(50), Duration.ofMillis(200))) {
            client.execute("query { me { id } }");
        }

        wireMock.verify(WireMock.postRequestedFor(WireMock.urlEqualTo("/v2"))
            .withHeader("Authorization", WireMock.equalTo("secret-token"))
            .withHeader("API-Version", WireMock.equalTo("2024-07"))
            .withRequestBody(WireMock.containing("\"query\"")));
    }

    @Test
    void retriesOn429ThenSucceeds() throws Exception {
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo("/v2"))
            .inScenario("retry")
            .whenScenarioStateIs(Scenario.STARTED)
            .willReturn(WireMock.aResponse().withStatus(429)
                .withHeader("Content-Type", "application/json")
                .withBody("{ \"error_data\": { \"retry_in_seconds\": 1 } }"))
            .willSetStateTo("done"));
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo("/v2"))
            .inScenario("retry")
            .whenScenarioStateIs("done")
            .willReturn(WireMock.okJson("{ \"data\": { \"me\": { \"id\": \"7\" } } }")));

        var runContext = runContextFactory.of();
        try (var client = new MondayClient(runContext, apiUrl(), "test-token", "2024-10", 3, Duration.ofMillis(50), Duration.ofMillis(200))) {
            var data = client.execute("query { me { id } }");
            assertThat(data, notNullValue());
            assertThat(data.get("me").get("id").asText(), is("7"));
        }
    }

    @Test
    void sendsVariables() throws Exception {
        stub("{ \"data\": { \"items\": [] } }");

        var runContext = runContextFactory.of();
        try (var client = new MondayClient(runContext, apiUrl(), "test-token", "2024-10", 3, Duration.ofMillis(50), Duration.ofMillis(200))) {
            client.execute("query ($id: ID!) { items(ids: [$id]) { id } }", Map.of("id", "9"));
        }

        wireMock.verify(WireMock.postRequestedFor(WireMock.urlEqualTo("/v2"))
            .withRequestBody(WireMock.matchingJsonPath("$.variables.id", WireMock.equalTo("9"))));
    }

    @Test
    void retriesOn429UsingHttpConfigurationRetryOptions() throws Exception {
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo("/v2"))
            .inScenario("options-retry")
            .whenScenarioStateIs(Scenario.STARTED)
            .willReturn(WireMock.aResponse().withStatus(429)
                .withHeader("Content-Type", "application/json")
                .withBody("{ \"error_data\": { \"retry_in_seconds\": 1 } }"))
            .willSetStateTo("second-429"));
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo("/v2"))
            .inScenario("options-retry")
            .whenScenarioStateIs("second-429")
            .willReturn(WireMock.aResponse().withStatus(429)
                .withHeader("Content-Type", "application/json")
                .withBody("{ \"error_data\": { \"retry_in_seconds\": 1 } }"))
            .willSetStateTo("done"));
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo("/v2"))
            .inScenario("options-retry")
            .whenScenarioStateIs("done")
            .willReturn(WireMock.okJson("{ \"data\": { \"me\": { \"id\": \"8\" } } }")));

        var options = HttpConfiguration.builder()
            .retry(Constant.builder().interval(Duration.ofMillis(20)).maxAttempts(2).build())
            .build();

        var runContext = runContextFactory.of();
        try (var client = new MondayClient(runContext, apiUrl(), "test-token", "2024-10", 1, Duration.ofMillis(50), Duration.ofMillis(200), options)) {
            var data = client.execute("query { me { id } }");
            assertThat(data.get("me").get("id").asText(), is("8"));
        }

        wireMock.verify(3, WireMock.postRequestedFor(WireMock.urlEqualTo("/v2")));
    }

    @Test
    void doesNotRetryOnNonRetryableHttpStatus() throws Exception {
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo("/v2"))
            .willReturn(WireMock.aResponse().withStatus(400)
                .withHeader("Content-Type", "application/json")
                .withBody("{ \"error_code\": \"ParseError\", \"error_message\": \"bad query\" }")));

        var runContext = runContextFactory.of();
        try (var client = new MondayClient(runContext, apiUrl(), "test-token", "2024-10", 3, Duration.ofMillis(20), Duration.ofMillis(100))) {
            var ex = assertThrows(IllegalStateException.class, () -> client.execute("invalid"));
            assertThat(ex.getMessage(), containsString("ParseError"));
        }

        wireMock.verify(1, WireMock.postRequestedFor(WireMock.urlEqualTo("/v2")));
    }

    @Test
    void stopsRetrying429WhenMaxAttemptsExhausted() throws Exception {
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo("/v2"))
            .willReturn(WireMock.aResponse().withStatus(429)
                .withHeader("Content-Type", "application/json")
                .withBody("{ \"error_data\": { \"retry_in_seconds\": 1 } }")));

        var options = HttpConfiguration.builder()
            .retry(Constant.builder().interval(Duration.ofMillis(20)).maxAttempts(1).build())
            .build();

        var runContext = runContextFactory.of();
        try (var client = new MondayClient(runContext, apiUrl(), "test-token", "2024-10", 3, Duration.ofMillis(20), Duration.ofMillis(100), options)) {
            var ex = assertThrows(IllegalStateException.class, () -> client.execute("query { me { id } }"));
            assertThat(ex.getMessage(), containsString("RATE_LIMITED"));
        }

        // Apache HttpClient performs 1 internal retry on 429 per Kestra attempt, so maxAttempts=1 sends 2 requests.
        wireMock.verify(2, WireMock.postRequestedFor(WireMock.urlEqualTo("/v2")));
    }

    @Test
    void retriesOnComplexityBudgetExhaustedThenSucceeds() throws Exception {
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo("/v2"))
            .inScenario("complexity")
            .whenScenarioStateIs(Scenario.STARTED)
            .willReturn(WireMock.okJson("{ \"error_code\": \"COMPLEXITY_BUDGET_EXHAUSTED\" }"))
            .willSetStateTo("done"));
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo("/v2"))
            .inScenario("complexity")
            .whenScenarioStateIs("done")
            .willReturn(WireMock.okJson("{ \"data\": { \"me\": { \"id\": \"11\" } } }")));

        var options = HttpConfiguration.builder()
            .retry(Constant.builder().interval(Duration.ofMillis(20)).maxAttempts(2).build())
            .build();

        var runContext = runContextFactory.of();
        try (var client = new MondayClient(runContext, apiUrl(), "test-token", "2024-10", 1, Duration.ofMillis(50), Duration.ofMillis(200), options)) {
            var data = client.execute("query { me { id } }");
            assertThat(data.get("me").get("id").asText(), is("11"));
        }

        wireMock.verify(2, WireMock.postRequestedFor(WireMock.urlEqualTo("/v2")));
    }

    @Test
    void retriesOn429UsingLegacyMaxRetriesWhenOptionsOnlySetsTimeout() throws Exception {
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo("/v2"))
            .inScenario("timeout-only-options")
            .whenScenarioStateIs(Scenario.STARTED)
            .willReturn(WireMock.aResponse().withStatus(429)
                .withHeader("Content-Type", "application/json")
                .withBody("{ \"error_data\": { \"retry_in_seconds\": 1 } }"))
            .willSetStateTo("second-429"));
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo("/v2"))
            .inScenario("timeout-only-options")
            .whenScenarioStateIs("second-429")
            .willReturn(WireMock.aResponse().withStatus(429)
                .withHeader("Content-Type", "application/json")
                .withBody("{ \"error_data\": { \"retry_in_seconds\": 1 } }"))
            .willSetStateTo("done"));
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo("/v2"))
            .inScenario("timeout-only-options")
            .whenScenarioStateIs("done")
            .willReturn(WireMock.okJson("{ \"data\": { \"me\": { \"id\": \"12\" } } }")));

        var options = HttpConfiguration.builder()
            .timeout(TimeoutConfiguration.builder().readIdleTimeout(Property.ofValue(Duration.ofSeconds(5))).build())
            .build();

        var runContext = runContextFactory.of();
        try (var client = new MondayClient(runContext, apiUrl(), "test-token", "2024-10", 2, Duration.ofMillis(20), Duration.ofMillis(100), options)) {
            var data = client.execute("query { me { id } }");
            assertThat(data.get("me").get("id").asText(), is("12"));
        }

        wireMock.verify(3, WireMock.postRequestedFor(WireMock.urlEqualTo("/v2")));
    }

    @Test
    void logsWarnOnEach429() throws Exception {
        var logs = new CopyOnWriteArrayList<LogEntry>();
        TestsUtils.receive(logQueue, l -> logs.add(l.getLeft()));

        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo("/v2"))
            .inScenario("warn-429")
            .whenScenarioStateIs(Scenario.STARTED)
            .willReturn(WireMock.aResponse().withStatus(429))
            .willSetStateTo("second-429"));
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo("/v2"))
            .inScenario("warn-429")
            .whenScenarioStateIs("second-429")
            .willReturn(WireMock.aResponse().withStatus(429))
            .willSetStateTo("done"));
        wireMock.stubFor(WireMock.post(WireMock.urlEqualTo("/v2"))
            .inScenario("warn-429")
            .whenScenarioStateIs("done")
            .willReturn(WireMock.okJson("{ \"data\": { \"me\": { \"id\": \"13\" } } }")));

        var task = GetMe.builder()
            .id(randomId())
            .type(GetMe.class.getName())
            .apiToken(Property.ofValue("test-token"))
            .apiUrl(Property.ofValue(apiUrl()))
            .retryInterval(Property.ofValue(Duration.ofMillis(20)))
            .build();
        var runContext = TestsUtils.mockRunContext(runContextFactory, task, Map.of());

        var output = task.run(runContext);
        assertThat(output.getUser().get("id"), is("13"));

        var deadline = System.currentTimeMillis() + 5000;
        while (logs.stream().noneMatch(l -> l.getLevel() == Level.WARN) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertThat(logs.stream().anyMatch(l -> l.getLevel() == Level.WARN && l.getMessage().contains("Monday rate limit hit (HTTP 429)")), is(true));
    }
}
