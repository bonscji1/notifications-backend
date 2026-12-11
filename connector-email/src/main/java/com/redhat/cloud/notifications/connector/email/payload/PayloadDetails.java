package com.redhat.cloud.notifications.connector.email.payload;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Represents the response sent by the engine when requested for a payload.
 * @param contents the received payload contents.
 */
public record PayloadDetails(@JsonProperty("contents") String contents) {
    /**
     * The key for the identifier of the payload which will go in the JSON
     * payload that we send over Kafka.
     */
    public static final String PAYLOAD_DETAILS_ID_KEY = "payload_details_id";

    /**
     * Marks a payload reference as aggregated content, merged by the email message handler with the message's
     * email wrapper instead of mapped as a full notification payload. Duplicated from the engine on purpose:
     * no compile-scope dependency on it.
     */
    public static final String AGGREGATED_CONTENT_MARKER_KEY = "aggregated_content";
}
