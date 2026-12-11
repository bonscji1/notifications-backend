package com.redhat.cloud.notifications.processors.email;

import com.redhat.cloud.notifications.MicrometerAssertionHelper;
import com.redhat.cloud.notifications.config.EngineConfig;
import com.redhat.cloud.notifications.db.ResourceHelpers;
import com.redhat.cloud.notifications.db.repositories.EmailAggregationRepository;
import com.redhat.cloud.notifications.db.repositories.EndpointRepository;
import com.redhat.cloud.notifications.ingress.Action;
import com.redhat.cloud.notifications.ingress.Context;
import com.redhat.cloud.notifications.ingress.Metadata;
import com.redhat.cloud.notifications.ingress.Parser;
import com.redhat.cloud.notifications.ingress.Payload;
import com.redhat.cloud.notifications.models.AggregatedDigest;
import com.redhat.cloud.notifications.models.AggregatedPayloadEntry;
import com.redhat.cloud.notifications.models.AggregationCommand;
import com.redhat.cloud.notifications.models.Application;
import com.redhat.cloud.notifications.models.Endpoint;
import com.redhat.cloud.notifications.models.EndpointType;
import com.redhat.cloud.notifications.models.Environment;
import com.redhat.cloud.notifications.models.Event;
import com.redhat.cloud.notifications.models.EventAggregationCriterion;
import com.redhat.cloud.notifications.models.SubscriptionType;
import com.redhat.cloud.notifications.models.SystemSubscriptionProperties;
import com.redhat.cloud.notifications.processors.ConnectorSender;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.smallrye.reactive.messaging.memory.InMemoryConnector;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import jakarta.enterprise.inject.Any;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.NoResultException;
import org.apache.commons.lang3.RandomStringUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.redhat.cloud.notifications.events.EventConsumer.INGRESS_CHANNEL;
import static com.redhat.cloud.notifications.models.SubscriptionType.DAILY;
import static com.redhat.cloud.notifications.models.SubscriptionType.WEEKLY;
import static com.redhat.cloud.notifications.processors.email.EmailAggregationProcessor.AGGREGATION_COMMAND_ERROR_COUNTER_NAME;
import static com.redhat.cloud.notifications.processors.email.EmailAggregationProcessor.AGGREGATION_COMMAND_PROCESSED_COUNTER_NAME;
import static com.redhat.cloud.notifications.processors.email.EmailAggregationProcessor.AGGREGATION_COMMAND_REJECTED_COUNTER_NAME;
import static com.redhat.cloud.notifications.processors.email.EmailAggregationProcessor.AGGREGATION_CONSUMED_TIMER_NAME;
import static java.time.ZoneOffset.UTC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Tests how the engine routes aggregation triggers that carry the aggregator's payload entries, and its
 * fallback to the legacy aggregation when they are unusable. The aggregation itself is tested in the aggregator.
 */
@QuarkusTest
class EmailAggregationProcessorStoredPayloadTest {

    private static final String BUNDLE_NAME = "console";
    private static final String APP_NAME = "notifications";

    @Inject
    @Any
    InMemoryConnector inMemoryConnector;

    @InjectSpy
    EmailAggregationRepository emailAggregationRepository;

    @InjectMock
    ConnectorSender connectorSender;

    @InjectMock
    EndpointRepository endpointRepository;

    @Inject
    MicrometerAssertionHelper micrometerAssertionHelper;

    @Inject
    EngineConfig engineConfig;

    @Inject
    Environment environment;

    @Inject
    ResourceHelpers resourceHelpers;

    @Inject
    EntityManager entityManager;

    String orgId;
    Endpoint endpoint;

    @BeforeEach
    void beforeEach() {
        orgId = RandomStringUtils.secure().nextAlphanumeric(6);
        micrometerAssertionHelper.removeDynamicTimer(AGGREGATION_CONSUMED_TIMER_NAME);
        micrometerAssertionHelper.saveCounterValuesBeforeTest(AGGREGATION_COMMAND_REJECTED_COUNTER_NAME, AGGREGATION_COMMAND_PROCESSED_COUNTER_NAME, AGGREGATION_COMMAND_ERROR_COUNTER_NAME);
        createAggregatorEventTypeIfNeeded("aggregation");
        createAggregatorEventTypeIfNeeded("weekly-aggregation");
        resourceHelpers.clearEvents();
        resourceHelpers.deleteBundle("rhel");
        resourceHelpers.createBundle("rhel", "Red Hat Enterprise Linux");
        resourceHelpers.findOrCreateApplication("rhel", "advisor");
        endpoint = new Endpoint();
        endpoint.setId(UUID.randomUUID());
        endpoint.setType(EndpointType.EMAIL_SUBSCRIPTION);
        endpoint.setProperties(new SystemSubscriptionProperties());
        when(endpointRepository.getTargetEmailEndpointsForAggregation(anyString(), anySet())).thenReturn(List.of(endpoint));
    }

    @AfterEach
    void afterEach() {
        resourceHelpers.deleteApp("rhel", "advisor");
        resourceHelpers.clearEvents();
    }

    @Test
    void everyEntryIsRoutedThroughItsEndpointWithoutAggregatingAnything() {
        Endpoint otherEndpoint = new Endpoint();
        otherEndpoint.setId(UUID.randomUUID());
        otherEndpoint.setType(EndpointType.EMAIL_SUBSCRIPTION);
        otherEndpoint.setProperties(new SystemSubscriptionProperties());
        when(endpointRepository.getTargetEmailEndpointsForAggregation(anyString(), anySet())).thenReturn(List.of(endpoint, otherEndpoint));
        AggregatedPayloadEntry first = new AggregatedPayloadEntry(UUID.randomUUID(), endpoint.getId());
        AggregatedPayloadEntry second = new AggregatedPayloadEntry(UUID.randomUUID(), otherEndpoint.getId());

        send("aggregation", DAILY, List.of(first.toMap(), second.toMap()));

        ArgumentCaptor<Event> eventCaptor = ArgumentCaptor.forClass(Event.class);
        ArgumentCaptor<JsonObject> wrapperCaptor = ArgumentCaptor.forClass(JsonObject.class);
        verify(connectorSender, timeout(5000L)).sendStoredPayload(eventCaptor.capture(), eq(endpoint), eq(first.payloadDetailsId()), wrapperCaptor.capture());
        verify(connectorSender, timeout(5000L)).sendStoredPayload(any(Event.class), eq(otherEndpoint), eq(second.payloadDetailsId()), any(JsonObject.class));
        verify(connectorSender, never()).send(any(), any(), any());
        verify(emailAggregationRepository, never()).getEmailAggregationBasedOnEvent(any(EventAggregationCriterion.class), any(LocalDateTime.class), any(LocalDateTime.class), anyInt(), anyInt());
        assertEquals(orgId, eventCaptor.getValue().getOrgId());
        assertWrapperShape(wrapperCaptor.getValue(), 1);

        // The event display name is patched with the bundle name as before.
        entityManager.clear();
        Event stored = entityManager.find(Event.class, eventCaptor.getValue().getId());
        assertTrue(stored.getEventTypeDisplayName().endsWith(" - Red Hat Enterprise Linux"), stored.getEventTypeDisplayName());

        micrometerAssertionHelper.awaitAndAssertTimerIncrement(AGGREGATION_CONSUMED_TIMER_NAME, 1);
        micrometerAssertionHelper.assertCounterIncrement(AGGREGATION_COMMAND_ERROR_COUNTER_NAME, 0);
    }

    @Test
    void severalEntriesCanShareTheSameEndpoint() {
        AggregatedPayloadEntry first = new AggregatedPayloadEntry(UUID.randomUUID(), endpoint.getId());
        AggregatedPayloadEntry second = new AggregatedPayloadEntry(UUID.randomUUID(), endpoint.getId());

        send("aggregation", DAILY, List.of(first.toMap(), second.toMap()));

        ArgumentCaptor<JsonObject> wrapperCaptor = ArgumentCaptor.forClass(JsonObject.class);
        verify(connectorSender, timeout(5000L)).sendStoredPayload(any(Event.class), eq(endpoint), eq(first.payloadDetailsId()), wrapperCaptor.capture());
        verify(connectorSender, timeout(5000L)).sendStoredPayload(any(Event.class), eq(endpoint), eq(second.payloadDetailsId()), wrapperCaptor.capture());
        verify(connectorSender, never()).send(any(), any(), any());
        // The wrapper is identical for every entry of the trigger: it is built once and shared.
        assertSame(wrapperCaptor.getAllValues().get(0), wrapperCaptor.getAllValues().get(1));
        assertWrapperShape(wrapperCaptor.getAllValues().get(0), 1);
        micrometerAssertionHelper.awaitAndAssertTimerIncrement(AGGREGATION_CONSUMED_TIMER_NAME, 1);
        micrometerAssertionHelper.assertCounterIncrement(AGGREGATION_COMMAND_ERROR_COUNTER_NAME, 0);
    }

    @Test
    void weeklyTriggerIsRoutedTheSameWay() {
        AggregatedPayloadEntry entry = new AggregatedPayloadEntry(UUID.randomUUID(), endpoint.getId());

        send("weekly-aggregation", WEEKLY, List.of(entry.toMap()));

        ArgumentCaptor<JsonObject> wrapperCaptor = ArgumentCaptor.forClass(JsonObject.class);
        verify(connectorSender, timeout(5000L)).sendStoredPayload(any(Event.class), eq(endpoint), eq(entry.payloadDetailsId()), wrapperCaptor.capture());
        assertWrapperShape(wrapperCaptor.getValue(), 1);
        verify(emailAggregationRepository, never()).getEmailAggregationBasedOnEvent(any(EventAggregationCriterion.class), any(LocalDateTime.class), any(LocalDateTime.class), anyInt(), anyInt());
    }

    @Test
    void anEntryWithAnUnknownEndpointFallsBackToTheLegacyAggregation() {
        AggregatedPayloadEntry known = new AggregatedPayloadEntry(UUID.randomUUID(), endpoint.getId());
        AggregatedPayloadEntry unknown = new AggregatedPayloadEntry(UUID.randomUUID(), UUID.randomUUID());

        send("aggregation", DAILY, List.of(known.toMap(), unknown.toMap()));

        assertFellBackToLegacyAggregation();
    }

    @Test
    void entriesMissingAFieldFallBackToTheLegacyAggregation() {
        send("aggregation", DAILY, List.of(Map.of("payload_details_id", UUID.randomUUID().toString())));

        assertFellBackToLegacyAggregation();
    }

    @Test
    void aValueThatIsNotAListOfEntriesFallsBackToTheLegacyAggregation() {
        send("aggregation", DAILY, "not a list of entries");

        assertFellBackToLegacyAggregation();
    }

    @Test
    void anEmptyListFallsBackToTheLegacyAggregation() {
        send("aggregation", DAILY, List.of());

        assertFellBackToLegacyAggregation();
    }

    /*
     * Nothing is routed through the new chain; the org is aggregated here as with the flag off. No events
     * exist in this class, so the legacy aggregation finds nothing to send.
     */
    private void assertFellBackToLegacyAggregation() {
        micrometerAssertionHelper.awaitAndAssertCounterIncrement(AGGREGATION_COMMAND_ERROR_COUNTER_NAME, 1);
        verify(emailAggregationRepository, timeout(5000L)).getEmailAggregationBasedOnEvent(any(EventAggregationCriterion.class), any(LocalDateTime.class), any(LocalDateTime.class), anyInt(), anyInt());
        micrometerAssertionHelper.awaitAndAssertTimerIncrement(AGGREGATION_CONSUMED_TIMER_NAME, 1);
        verifyNoInteractions(connectorSender);
    }

    /*
     * Asserts the wrapper's shape: content marker, HCC sender, environment, and the recipient settings merged
     * from the trigger's endpoints (identical endpoints dedupe, hence the expected count).
     */
    private void assertWrapperShape(JsonObject wrapper, int expectedRecipientSettings) {
        assertTrue(wrapper.getBoolean(AggregatedDigest.AGGREGATED_CONTENT_MARKER_KEY), "the aggregated content marker should be set");
        assertEquals(engineConfig.getRhHccSender(), wrapper.getString("email_sender"));
        assertEquals(JsonObject.mapFrom(environment), wrapper.getJsonObject("environment"));
        JsonArray recipientSettings = wrapper.getJsonArray("recipient_settings");
        assertEquals(expectedRecipientSettings, recipientSettings.size());
        for (Object setting : recipientSettings) {
            JsonObject jsonSetting = (JsonObject) setting;
            assertFalse(jsonSetting.getBoolean("admins_only"));
            assertFalse(jsonSetting.getBoolean("ignore_user_preferences"));
        }
    }

    private void send(String eventTypeName, SubscriptionType subscriptionType, Object aggregatedPayloads) {
        Application application = resourceHelpers.findOrCreateApplication("rhel", "advisor");
        EventAggregationCriterion key = new EventAggregationCriterion(orgId, application.getBundleId(), application.getId(), "rhel", "advisor");
        AggregationCommand command = new AggregationCommand(key, LocalDateTime.now(UTC).minusDays(1), LocalDateTime.now(UTC).plusDays(1), subscriptionType);

        Payload.PayloadBuilder payloadBuilder = new Payload.PayloadBuilder();
        JsonObject.mapFrom(command).getMap().forEach(payloadBuilder::withAdditionalProperty);
        List<com.redhat.cloud.notifications.ingress.Event> events = new ArrayList<>();
        events.add(new com.redhat.cloud.notifications.ingress.Event.EventBuilder()
            .withMetadata(new Metadata.MetadataBuilder().build())
            .withPayload(payloadBuilder.build())
            .build());

        Action action = new Action.ActionBuilder()
            .withBundle(BUNDLE_NAME)
            .withApplication(APP_NAME)
            .withEventType(eventTypeName)
            .withOrgId(orgId)
            .withTimestamp(LocalDateTime.now(UTC))
            .withEvents(events)
            .withContext(Context.builder().withAdditionalProperty(AggregatedPayloadEntry.CONTEXT_KEY, aggregatedPayloads).build())
            .build();

        inMemoryConnector.source(INGRESS_CHANNEL).send(Parser.encode(action));
    }

    private void createAggregatorEventTypeIfNeeded(String eventTypeName) {
        Application aggregatorApp = resourceHelpers.findOrCreateApplication(BUNDLE_NAME, APP_NAME);
        try {
            resourceHelpers.findEventType(aggregatorApp.getId(), eventTypeName);
        } catch (NoResultException nre) {
            resourceHelpers.createEventType(aggregatorApp.getId(), eventTypeName);
        }
    }
}
