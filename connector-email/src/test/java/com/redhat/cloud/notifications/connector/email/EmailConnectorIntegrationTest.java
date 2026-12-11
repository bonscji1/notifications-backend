package com.redhat.cloud.notifications.connector.email;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.redhat.cloud.notifications.MockServerLifecycleManager;
import com.redhat.cloud.notifications.connector.email.config.EmailConnectorConfig;
import com.redhat.cloud.notifications.connector.email.model.EmailNotification;
import com.redhat.cloud.notifications.connector.email.model.aggregation.ApplicationAggregatedData;
import com.redhat.cloud.notifications.connector.email.model.settings.RecipientSettings;
import com.redhat.cloud.notifications.connector.email.model.settings.User;
import com.redhat.cloud.notifications.connector.email.payload.PayloadDetails;
import com.redhat.cloud.notifications.connector.email.processors.bop.BOPManager;
import com.redhat.cloud.notifications.connector.v2.BaseConnectorIntegrationTest;
import com.redhat.cloud.notifications.qute.templates.TemplateService;
import helpers.TestHelpers;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.smallrye.reactive.messaging.ce.OutgoingCloudEventMetadata;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.eclipse.microprofile.reactive.messaging.Message;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.redhat.cloud.notifications.connector.email.CloudEventHistoryBuilder.TOTAL_RECIPIENTS_KEY;
import static com.redhat.cloud.notifications.connector.v2.metrics.ConnectorMetrics.INTEGRATION_TIME_TIMER_NAME;
import static com.redhat.cloud.notifications.connector.v2.metrics.ConnectorMetrics.SENT_COUNTER_NAME;
import static com.redhat.cloud.notifications.connector.v2.metrics.ConnectorMetrics.TAG_APPLICATION;
import static com.redhat.cloud.notifications.connector.v2.metrics.ConnectorMetrics.TAG_BUNDLE;
import static com.redhat.cloud.notifications.connector.v2.metrics.ConnectorMetrics.TAG_CONNECTOR;
import static com.redhat.cloud.notifications.connector.v2.metrics.ConnectorMetrics.TAG_EVENT_TYPE;
import static email.TestAdvisorTemplate.JSON_ADVISOR_DEFAULT_AGGREGATION_CONTEXT;
import static email.TestInventoryTemplate.JSON_INVENTORY_DEFAULT_AGGREGATION_CONTEXT;
import static email.TestPatchTemplate.JSON_PATCH_DEFAULT_AGGREGATION_CONTEXT;
import static email.TestResourceOptimizationTemplate.JSON_RESOURCE_OPTIMIZATION_DEFAULT_AGGREGATION_CONTEXT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@QuarkusTest
@QuarkusTestResource(TestLifecycleManager.class)
class EmailConnectorIntegrationTest extends BaseConnectorIntegrationTest {

    private static final String PATCH_TEST_EVENT = "{\"account_id\":\"\",\"application\":\"patch\",\"bundle\":\"rhel\",\"context\":{\"system_check_in\":\"2022-08-03T15:22:42.199046\",\"start_time\":\"2022-08-03T15:22:42.199046\",\"patch\":{\"Alpha\":[\"advA\",\"advB\",\"advC\"],\"Roman\":[\"advI\",\"advII\",\"advIII\"],\"Numerical\":[\"adv1\",\"adv2\"]}},\"event_type\":\"new-advisory\",\"events\":[{\"metadata\":{},\"payload\":{\"advisory_name\":\"name 1\",\"synopsis\":\"synopsis 1\"}},{\"metadata\":{},\"payload\":{\"advisory_name\":\"name 2\",\"synopsis\":\"synopsis 2\"}}],\"orgId\":\"default-org-id\",\"timestamp\":\"2022-10-03T15:22:13.000000025\",\"severity\":\"MODERATE\",\"source\":{\"application\":{\"display_name\":\"Patch\"},\"bundle\":{\"display_name\":\"Red Hat Enterprise Linux\"},\"event_type\":{\"display_name\":\"New Advisory\"}},\"environment\":{\"url\":\"https://localhost\",\"ocmUrl\":\"https://localhost\"},\"pendo_message\":null,\"ignore_user_preferences\":true}";

    @InjectSpy
    EmailConnectorConfig emailConnectorConfig;

    @Inject
    ObjectMapper objectMapper;

    @InjectSpy
    BOPManager bopManager;

    @Inject
    TemplateService templateService;

    @Override
    protected JsonObject buildIncomingPayload(String targetUrl) {
        return buildEmailPayload(buildInstantEmailContext(), false, null);
    }

    @Override
    protected String getConnectorSpecificTargetUrl() {
        return getMockServerUrl();
    }

    private void setupMocks(Integer recipientsStatus, String recipientsBody, Integer bopStatus, Integer delayMs) {
        MockServerLifecycleManager.getClient().resetAll();

        if (recipientsStatus != null) {
            var responseBuilder = aResponse()
                .withStatus(recipientsStatus)
                .withHeader("Content-Type", "application/json")
                .withBody(recipientsBody != null ? recipientsBody : "");

            if (delayMs != null && delayMs > 0) {
                responseBuilder.withFixedDelay(delayMs);
            }

            MockServerLifecycleManager.getClient().stubFor(
                put(urlEqualTo("/internal/recipients-resolver"))
                    .willReturn(responseBuilder)
            );
        }

        if (bopStatus != null) {
            var responseBuilder = aResponse()
                .withStatus(bopStatus)
                .withHeader("Content-Type", "application/json");

            if (delayMs != null && delayMs > 0) {
                responseBuilder.withFixedDelay(delayMs);
            }

            MockServerLifecycleManager.getClient().stubFor(
                post(urlEqualTo("/v1/sendEmails"))
                    .willReturn(responseBuilder)
            );
        }
    }

    @Test
    void testEmptyRecipients() {
        setupMocks(200, "[]", 200, null);

        JsonObject payload = buildEmailPayload(buildInstantEmailContext(), false, null);
        String cloudEventId = sendCloudEventMessage(payload);

        JsonObject data = waitForOutgoingMessage(cloudEventId);
        assertTrue(data.getBoolean("successful"));
        assertEquals(0, data.getJsonObject("details").getInteger(TOTAL_RECIPIENTS_KEY));

        assertMetricsIncrement(1, 0);
        assertHandlerDurationTimerRecorded(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void testWithRecipients(boolean emailsInternalOnlyEnabled) throws Exception {
        try {
            emailConnectorConfig.setEmailsInternalOnlyEnabled(emailsInternalOnlyEnabled);
            Set<User> users = TestUtils.createUsers("user-1", "user-2", "user-3", "user-4", "user-5", "user-6", "user-7");
            String strUsers = objectMapper.writeValueAsString(users);
            setupMocks(200, strUsers, 200, null);

            Set<String> additionalEmails = Set.of("redhat_user@redhat.com", "external_user@noway.com");
            int usersAndRecipientsTotalNumber = users.size() + additionalEmails.size();

            JsonObject payload = buildEmailPayload(buildInstantEmailContext(), false, additionalEmails);
            String cloudEventId = sendCloudEventMessage(payload);

            JsonObject data = waitForOutgoingMessage(cloudEventId);
            assertTrue(data.getBoolean("successful"));

            @SuppressWarnings("unchecked")
            final ArgumentCaptor<List<String>> listCaptor = ArgumentCaptor.forClass((Class) List.class);
            verify(bopManager, times(3))
                .sendToBop(listCaptor.capture(), anyString(), anyString(), anyString());

            checkRecipientsAndHistory(usersAndRecipientsTotalNumber, listCaptor.getAllValues(), data, emailsInternalOnlyEnabled, "external_user@noway.com");

            assertMetricsIncrement(1, 0);
            assertHandlerDurationTimerRecorded(1);
        } finally {
            emailConnectorConfig.setEmailsInternalOnlyEnabled(false);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void testWithRecipientsForDailyDigest(boolean emailsInternalOnlyEnabled) throws Exception {
        try {
            emailConnectorConfig.setEmailsInternalOnlyEnabled(emailsInternalOnlyEnabled);
            Set<User> users = TestUtils.createUsers("user-1", "user-2", "user-3", "user-4", "user-5", "user-6", "user-7");
            String strUsers = objectMapper.writeValueAsString(users);
            setupMocks(200, strUsers, 200, null);

            Set<String> additionalEmails = Set.of("redhat_user@redhat.com", "external_user@noway.com");
            int usersAndRecipientsTotalNumber = users.size() + additionalEmails.size();

            JsonObject payload = buildEmailPayload(buildRhelDailyDigestEmailContext(), true, additionalEmails);
            String cloudEventId = sendCloudEventMessage(payload);

            JsonObject data = waitForOutgoingMessage(cloudEventId);
            assertTrue(data.getBoolean("successful"));

            @SuppressWarnings("unchecked")
            final ArgumentCaptor<List<String>> listCaptor = ArgumentCaptor.forClass((Class) List.class);
            verify(bopManager, times(3))
                .sendToBop(listCaptor.capture(), anyString(), anyString(), anyString());

            checkRecipientsAndHistory(usersAndRecipientsTotalNumber, listCaptor.getAllValues(), data, emailsInternalOnlyEnabled, "external_user@noway.com");

            assertMetricsIncrement(1, 0);
            assertHandlerDurationTimerRecorded(1);
        } finally {
            emailConnectorConfig.setEmailsInternalOnlyEnabled(false);
        }
    }

    @Test
    void testBackwardCompatibilityDailyDigestWithoutSubscriptionType() throws Exception {
        // This test simulates processing old aggregation messages in Kafka that were created
        // before the subscription_type field was added. The connector should default to DAILY behavior.
        Set<User> users = TestUtils.createUsers("user-1", "user-2", "user-3");
        String strUsers = objectMapper.writeValueAsString(users);
        setupMocks(200, strUsers, 200, null);

        Set<String> additionalEmails = Set.of("test@redhat.com");
        int usersAndRecipientsTotalNumber = users.size() + additionalEmails.size();

        // Build payload without subscription_type field (simulating old messages in Kafka)
        RecipientSettings recipientSettings = new RecipientSettings(false, false, null, null, additionalEmails);
        EmailNotification emailNotification = new EmailNotification(
            "Not used",
            "123456",
            List.of(recipientSettings),
            new ArrayList<>(),
            new ArrayList<>(),
            false,
            null,
            buildRhelDailyDigestEmailContext(),
            true,
            null  // subscription_type is null (backward compatibility)
        );
        JsonObject payload = JsonObject.mapFrom(emailNotification);

        String cloudEventId = sendCloudEventMessage(payload);

        JsonObject data = waitForOutgoingMessage(cloudEventId);
        assertTrue(data.getBoolean("successful"), "Processing should succeed even without subscription_type field");

        @SuppressWarnings("unchecked")
        final ArgumentCaptor<List<String>> listCaptor = ArgumentCaptor.forClass((Class) List.class);
        verify(bopManager, times(2))
            .sendToBop(listCaptor.capture(), anyString(), anyString(), anyString());

        checkRecipientsAndHistory(usersAndRecipientsTotalNumber, listCaptor.getAllValues(), data, false, "test@redhat.com");

        assertMetricsIncrement(1, 0);
        assertHandlerDurationTimerRecorded(1);
    }

    @Test
    void testFailureFetchingRecipientsInternalError() {
        setupMocks(500, "", null, null);

        JsonObject payload = buildEmailPayload(buildInstantEmailContext(), false, null);
        String cloudEventId = sendCloudEventMessage(payload);

        JsonObject data = waitForOutgoingMessage(cloudEventId);
        assertFalse(data.getBoolean("successful"));
        assertEquals(0, data.getJsonObject("details").getInteger(TOTAL_RECIPIENTS_KEY));

        assertMetricsIncrement(0, 1);
        assertHandlerDurationTimerRecorded(1);
    }

    @Test
    void testFailureFetchingRecipientsTimeout() {
        setupMocks(200, "[]", null, 5000);

        JsonObject payload = buildEmailPayload(buildInstantEmailContext(), false, null);
        String cloudEventId = sendCloudEventMessage(payload);

        JsonObject data = waitForOutgoingMessage(cloudEventId);
        assertFalse(data.getBoolean("successful"));

        assertMetricsIncrement(0, 1);
        assertHandlerDurationTimerRecorded(1);
    }

    @Test
    void testFailureBopInternalError() throws Exception {
        Set<User> users = TestUtils.createUsers("user-1", "user-2", "user-3", "user-4", "user-5", "user-6", "user-7");
        String strUsers = objectMapper.writeValueAsString(users);
        setupMocks(200, strUsers, 500, null);

        JsonObject payload = buildEmailPayload(buildInstantEmailContext(), false, null);
        String cloudEventId = sendCloudEventMessage(payload);

        JsonObject data = waitForOutgoingMessage(cloudEventId);
        assertFalse(data.getBoolean("successful"));

        assertMetricsIncrement(0, 1);
        assertHandlerDurationTimerRecorded(1);
    }

    @Test
    void testFailureBopTimeout() throws Exception {
        Set<User> users = TestUtils.createUsers("user-1", "user-2", "user-3", "user-4", "user-5", "user-6", "user-7");
        String strUsers = objectMapper.writeValueAsString(users);

        MockServerLifecycleManager.getClient().resetAll();
        MockServerLifecycleManager.getClient().stubFor(
            put(urlEqualTo("/internal/recipients-resolver"))
                .willReturn(aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(strUsers))
        );
        MockServerLifecycleManager.getClient().stubFor(
            post(urlEqualTo("/v1/sendEmails"))
                .willReturn(aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withFixedDelay(5000))
        );

        JsonObject payload = buildEmailPayload(buildInstantEmailContext(), false, null);
        String cloudEventId = sendCloudEventMessage(payload);

        JsonObject data = waitForOutgoingMessage(cloudEventId);
        assertFalse(data.getBoolean("successful"));

        assertMetricsIncrement(0, 1);
        assertHandlerDurationTimerRecorded(1);
    }

    /**
     * Parity test: both message shapes carry the same digest — the legacy one as a full email notification,
     * the aggregated one as the wrapper plus payload id with the generic content stored in the engine — and
     * must produce the same rendered email.
     */
    @Test
    void testAggregatedContentDigestMatchesLegacyDigestMessage() throws Exception {
        Set<User> users = TestUtils.createUsers("user-1", "user-2", "user-3");
        String strUsers = objectMapper.writeValueAsString(users);
        setupMocks(200, strUsers, 200, null);

        Map<String, Object> digestContext = buildRhelDailyDigestEmailContext();
        Set<String> subscribers = Set.of("user-1", "user-2", "user-3");
        String sender = "noreply@redhat.com";

        // The legacy message: a full email notification.
        RecipientSettings recipientSettings = new RecipientSettings(false, false, null, null, null);
        EmailNotification legacyNotification = new EmailNotification(
            sender,
            "123456",
            List.of(recipientSettings),
            subscribers,
            new ArrayList<>(),
            false,
            null,
            digestContext,
            true,
            "DAILY"
        );
        String legacyCloudEventId = sendCloudEventMessage(JsonObject.mapFrom(legacyNotification));
        JsonObject legacyData = waitForOutgoingMessageWithId(legacyCloudEventId);
        assertTrue(legacyData.getBoolean("successful"), "the legacy digest message should be processed");

        // The aggregated message: the wrapper next to the payload id, the generic content stored in the engine.
        @SuppressWarnings("unchecked")
        Map<String, Object> environment = (Map<String, Object>) digestContext.get("environment");
        UUID payloadDetailsId = UUID.randomUUID();
        JsonObject genericContent = new JsonObject()
            .put("org_id", "123456")
            .put("endpoint_id", UUID.randomUUID())
            .put("subscription_type", "DAILY")
            .put("recipients", subscribers)
            .put("bundle_name", digestContext.get("bundle_name"))
            .put("bundle_display_name", digestContext.get("bundle_display_name"))
            .put("applications", digestContext.get("application_aggregated_data_list"));
        MockServerLifecycleManager.getClient().stubFor(
            get(urlEqualTo("/internal/payloads/" + payloadDetailsId))
                .willReturn(aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(new JsonObject().put("contents", genericContent.encode()).encode()))
        );

        JsonObject aggregatedMessage = new JsonObject()
            .put(PayloadDetails.PAYLOAD_DETAILS_ID_KEY, payloadDetailsId.toString())
            .put(PayloadDetails.AGGREGATED_CONTENT_MARKER_KEY, true)
            .put("email_sender", sender)
            .put("recipient_settings", new JsonArray(objectMapper.convertValue(List.of(recipientSettings), List.class)))
            .put("environment", new JsonObject(environment));
        String aggregatedCloudEventId = sendCloudEventMessage(aggregatedMessage);
        JsonObject aggregatedData = waitForOutgoingMessageWithId(aggregatedCloudEventId);
        assertTrue(aggregatedData.getBoolean("successful"), "the aggregated content message should be processed");

        // With three users and up to four recipients per email, each message produces exactly one BOP call.
        @SuppressWarnings("unchecked")
        final ArgumentCaptor<List<String>> listCaptor = ArgumentCaptor.forClass((Class) List.class);
        final ArgumentCaptor<String> subjectCaptor = ArgumentCaptor.forClass(String.class);
        final ArgumentCaptor<String> bodyCaptor = ArgumentCaptor.forClass(String.class);
        final ArgumentCaptor<String> senderCaptor = ArgumentCaptor.forClass(String.class);
        verify(bopManager, times(2)).sendToBop(listCaptor.capture(), subjectCaptor.capture(), bodyCaptor.capture(), senderCaptor.capture());

        assertEquals(subjectCaptor.getAllValues().get(0), subjectCaptor.getAllValues().get(1), "the rendered subject should be identical");
        assertEquals(bodyCaptor.getAllValues().get(0), bodyCaptor.getAllValues().get(1), "the rendered body should be identical");
        assertEquals(listCaptor.getAllValues().get(0), listCaptor.getAllValues().get(1), "the resolved recipients should be identical");
        assertEquals(senderCaptor.getAllValues().get(0), senderCaptor.getAllValues().get(1), "the sender should be identical");
    }

    // --- Helper methods ---

    /*
     * Waits for the outgoing message with the given CloudEvent id, ignoring other tests' in-flight messages
     * (the base class helper fails on those).
     */
    private JsonObject waitForOutgoingMessageWithId(String expectedCloudEventId) {
        Awaitility.await().until(() -> outgoingMessageSink.received().stream()
            .anyMatch(message -> expectedCloudEventId.equals(outgoingCloudEventId(message))));
        Message<String> message = outgoingMessageSink.received().stream()
            .filter(m -> expectedCloudEventId.equals(outgoingCloudEventId(m)))
            .findFirst().orElseThrow();
        return new JsonObject(message.getPayload());
    }

    private static String outgoingCloudEventId(Message<String> message) {
        return message.getMetadata(OutgoingCloudEventMetadata.class).orElseThrow().getId();
    }

    private JsonObject buildEmailPayload(Map<String, Object> eventData, boolean isDailyDigest, Set<String> emailRecipients) {
        RecipientSettings recipientSettings = new RecipientSettings(false, false, null, null, emailRecipients);

        EmailNotification emailNotification = new EmailNotification(
            "Not used",
            "123456",
            List.of(recipientSettings),
            new ArrayList<>(),
            new ArrayList<>(),
            false,
            null,
            eventData,
            isDailyDigest,
            isDailyDigest ? "DAILY" : "INSTANT"
        );

        return JsonObject.mapFrom(emailNotification);
    }

    private static void checkRecipientsAndHistory(int usersAndRecipientsTotalNumber, List<List<String>> recipientsSentToBop,
                                                  JsonObject data, boolean emailsInternalOnlyEnabled, String filteredRecipient) {
        Set<String> receivedEmails = new HashSet<>();
        for (List<String> recipientsList : recipientsSentToBop) {
            assertTrue(recipientsList.size() <= 3);
            receivedEmails.addAll(recipientsList);
        }

        if (emailsInternalOnlyEnabled) {
            assertFalse(receivedEmails.contains(filteredRecipient));
            assertEquals(usersAndRecipientsTotalNumber - 1, receivedEmails.size());
        } else {
            assertTrue(receivedEmails.contains(filteredRecipient));
            assertEquals(usersAndRecipientsTotalNumber, receivedEmails.size());
        }

        assertTrue(data.getBoolean("successful"));

        if (emailsInternalOnlyEnabled) {
            assertEquals(usersAndRecipientsTotalNumber - 1, data.getJsonObject("details").getInteger(TOTAL_RECIPIENTS_KEY));
        } else {
            assertEquals(usersAndRecipientsTotalNumber, data.getJsonObject("details").getInteger(TOTAL_RECIPIENTS_KEY));
        }
    }

    @Test
    void testEmailSentMetricForInstantNotification() throws Exception {
        Set<User> users = TestUtils.createUsers("user-1");
        String strUsers = objectMapper.writeValueAsString(users);
        setupMocks(200, strUsers, 200, 0);

        micrometerAssertionHelper.saveCounterValueWithTagsBeforeTest(
            SENT_COUNTER_NAME,
            TAG_CONNECTOR, "email_subscription",
            TAG_BUNDLE, "rhel",
            TAG_APPLICATION, "patch",
            TAG_EVENT_TYPE, "new-advisory"
        );
        micrometerAssertionHelper.saveTimerCountWithTagsBeforeTest(
            INTEGRATION_TIME_TIMER_NAME,
            TAG_CONNECTOR, "email_subscription",
            TAG_BUNDLE, "rhel",
            TAG_APPLICATION, "patch",
            TAG_EVENT_TYPE, "new-advisory"
        );

        JsonObject payload = buildEmailPayload(buildInstantEmailContext(), false, null);
        String cloudEventId = sendCloudEventMessage(payload);

        JsonObject data = waitForOutgoingMessage(cloudEventId);
        assertTrue(data.getBoolean("successful"));

        micrometerAssertionHelper.awaitAndAssertCounterIncrementWithTags(
            SENT_COUNTER_NAME, 1.0,
            TAG_CONNECTOR, "email_subscription",
            TAG_BUNDLE, "rhel",
            TAG_APPLICATION, "patch",
            TAG_EVENT_TYPE, "new-advisory"
        );
        micrometerAssertionHelper.awaitAndAssertTimerCountIncrementWithTags(
            INTEGRATION_TIME_TIMER_NAME, 1L,
            TAG_CONNECTOR, "email_subscription",
            TAG_BUNDLE, "rhel",
            TAG_APPLICATION, "patch",
            TAG_EVENT_TYPE, "new-advisory"
        );
    }

    @Test
    void testEmailSentMetricForDailyDigest() throws Exception {
        Set<User> users = TestUtils.createUsers("user-1");
        String strUsers = objectMapper.writeValueAsString(users);
        setupMocks(200, strUsers, 200, 0);

        micrometerAssertionHelper.saveCounterValueWithTagsBeforeTest(
            SENT_COUNTER_NAME,
            TAG_CONNECTOR, "email_subscription",
            TAG_BUNDLE, "unknown",
            TAG_APPLICATION, "unknown",
            TAG_EVENT_TYPE, "unknown"
        );
        micrometerAssertionHelper.saveTimerCountWithTagsBeforeTest(
            INTEGRATION_TIME_TIMER_NAME,
            TAG_CONNECTOR, "email_subscription",
            TAG_BUNDLE, "unknown",
            TAG_APPLICATION, "unknown",
            TAG_EVENT_TYPE, "unknown"
        );

        JsonObject payload = buildEmailPayload(buildRhelDailyDigestEmailContext(), true, null);
        String cloudEventId = sendCloudEventMessage(payload);

        JsonObject data = waitForOutgoingMessage(cloudEventId);
        assertTrue(data.getBoolean("successful"));

        // Daily digest emails don't carry bundle/application/event_type in the CloudEvent data,
        // so those tags default to "unknown".
        micrometerAssertionHelper.awaitAndAssertCounterIncrementWithTags(
            SENT_COUNTER_NAME, 1.0,
            TAG_CONNECTOR, "email_subscription",
            TAG_BUNDLE, "unknown",
            TAG_APPLICATION, "unknown",
            TAG_EVENT_TYPE, "unknown"
        );
        micrometerAssertionHelper.awaitAndAssertTimerCountIncrementWithTags(
            INTEGRATION_TIME_TIMER_NAME, 1L,
            TAG_CONNECTOR, "email_subscription",
            TAG_BUNDLE, "unknown",
            TAG_APPLICATION, "unknown",
            TAG_EVENT_TYPE, "unknown"
        );
    }

    private Map<String, Object> buildInstantEmailContext() {
        TypeReference<HashMap<String, Object>> typeRef = new TypeReference<>() { };
        try {
            return objectMapper.readValue(PATCH_TEST_EVENT, typeRef);
        } catch (JsonProcessingException e) {
            fail(e);
            return null;
        }
    }

    private Map<String, Object> buildRhelDailyDigestEmailContext() {
        TypeReference<HashMap<String, Object>> typeRef = new TypeReference<>() { };

        List<ApplicationAggregatedData> applicationAggregatedDataList = new ArrayList<>();
        try {
            applicationAggregatedDataList.add(new ApplicationAggregatedData(
                "advisor",
                objectMapper.readValue(JSON_ADVISOR_DEFAULT_AGGREGATION_CONTEXT, typeRef)
            ));
            applicationAggregatedDataList.add(new ApplicationAggregatedData(
                "compliance",
                templateService.convertActionToContextMap(TestHelpers.createComplianceAction())
            ));
            applicationAggregatedDataList.add(new ApplicationAggregatedData(
                "inventory",
                objectMapper.readValue(JSON_INVENTORY_DEFAULT_AGGREGATION_CONTEXT, typeRef)
            ));
            applicationAggregatedDataList.add(new ApplicationAggregatedData(
                "patch",
                objectMapper.readValue(JSON_PATCH_DEFAULT_AGGREGATION_CONTEXT, typeRef)
            ));
            applicationAggregatedDataList.add(new ApplicationAggregatedData(
                "resource-optimization",
                objectMapper.readValue(JSON_RESOURCE_OPTIMIZATION_DEFAULT_AGGREGATION_CONTEXT, typeRef)
            ));
            applicationAggregatedDataList.add(new ApplicationAggregatedData(
                "vulnerability",
                templateService.convertActionToContextMap(TestHelpers.createVulnerabilityAction())
            ));
        } catch (JsonProcessingException e) {
            fail(e);
        }

        Map<String, Object> additionalContext = new HashMap<>();
        additionalContext.put("environment", Map.of("url", "https://root.env.url.com"));
        additionalContext.put("bundle_name", "rhel");
        additionalContext.put("bundle_display_name", "Red Hat Enterprise Linux");
        additionalContext.put("pendo_message", null);
        additionalContext.put("application_aggregated_data_list", new JsonArray(objectMapper.convertValue(applicationAggregatedDataList, List.class)));

        return additionalContext;
    }
}
