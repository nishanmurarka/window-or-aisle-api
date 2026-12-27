package com.windoworaisle.api.itinerary;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.windoworaisle.api.exception.ApiFailure;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;

/**
 * Partial update payload for {@code PATCH /api/v1/itineraries/{id}/preferences}.
 * Custom deserialization distinguishes missing keys from explicit {@code null}, rejects
 * unknown fields, empty objects, duplicates, unknown enum codes, and more than 6 intentions.
 */
@JsonDeserialize(using = UpdateItineraryPreferencesRequest.Deserializer.class)
@Schema(
        name = "UpdateItineraryPreferencesRequest",
        description = "At least one of intentions or isVisible must be provided. Missing keys are unchanged; [] clears intentions; null is rejected.")
public final class UpdateItineraryPreferencesRequest {
    private static final int MAX_INTENTIONS = 6;

    private final boolean intentionsPresent;
    private final List<TravelIntention> intentions;
    private final boolean isVisiblePresent;
    private final Boolean isVisible;

    public UpdateItineraryPreferencesRequest(
            boolean intentionsPresent,
            List<TravelIntention> intentions,
            boolean isVisiblePresent,
            Boolean isVisible) {
        this.intentionsPresent = intentionsPresent;
        this.intentions = intentions == null ? List.of() : List.copyOf(intentions);
        this.isVisiblePresent = isVisiblePresent;
        this.isVisible = isVisible;
    }

    public boolean isIntentionsPresent() {
        return intentionsPresent;
    }

    @ArraySchema(
            maxItems = MAX_INTENTIONS,
            uniqueItems = true,
            schema = @Schema(implementation = TravelIntention.class))
    @Schema(description = "Optional list of trip-specific travel intentions. Empty array clears all selections.")
    public List<TravelIntention> getIntentions() {
        return intentions;
    }

    public boolean isIsVisiblePresent() {
        return isVisiblePresent;
    }

    @Schema(name = "isVisible", description = "Optional visibility toggle for same-flight discovery.")
    public Boolean getIsVisible() {
        return isVisible;
    }

    static final class Deserializer extends StdDeserializer<UpdateItineraryPreferencesRequest> {
        Deserializer() {
            super(UpdateItineraryPreferencesRequest.class);
        }

        @Override
        public UpdateItineraryPreferencesRequest deserialize(JsonParser parser, DeserializationContext ctx)
                throws IOException {
            JsonNode root = parser.getCodec().readTree(parser);
            if (root == null || !root.isObject()) {
                throw ApiFailure.invalid("Request body must be a JSON object.");
            }
            if (root.isEmpty()) {
                throw ApiFailure.invalid("Provide at least one field to update: intentions or isVisible.");
            }

            for (Map.Entry<String, JsonNode> entry : root.properties()) {
                String name = entry.getKey();
                if (!"intentions".equals(name) && !"isVisible".equals(name)) {
                    throw ApiFailure.invalid("Unknown preference field: " + name + ".");
                }
            }

            boolean intentionsPresent = root.has("intentions");
            List<TravelIntention> parsedIntentions = List.of();
            if (intentionsPresent) {
                JsonNode node = root.get("intentions");
                if (node == null || node.isNull() || !node.isArray()) {
                    throw ApiFailure.invalid("intentions must be an array of valid TravelIntention codes.");
                }
                if (node.size() > MAX_INTENTIONS) {
                    throw ApiFailure.invalid("At most " + MAX_INTENTIONS + " intentions may be selected.");
                }
                EnumSet<TravelIntention> seen = EnumSet.noneOf(TravelIntention.class);
                List<TravelIntention> collected = new ArrayList<>(node.size());
                for (JsonNode element : node) {
                    if (element == null || !element.isTextual()) {
                        throw ApiFailure.invalid("Each intention must be a valid TravelIntention code.");
                    }
                    String code = element.asText();
                    TravelIntention intention;
                    try {
                        intention = TravelIntention.valueOf(code);
                    } catch (IllegalArgumentException ignored) {
                        throw ApiFailure.invalid("Unknown travel intention: " + code + ".");
                    }
                    if (!seen.add(intention)) {
                        throw ApiFailure.invalid("Duplicate travel intention: " + code + ".");
                    }
                    collected.add(intention);
                }
                parsedIntentions = TravelIntention.canonicalize(collected);
            }

            boolean isVisiblePresent = root.has("isVisible");
            Boolean parsedVisible = null;
            if (isVisiblePresent) {
                JsonNode node = root.get("isVisible");
                if (node == null || node.isNull() || !node.isBoolean()) {
                    throw ApiFailure.invalid("isVisible must be a boolean.");
                }
                parsedVisible = node.booleanValue();
            }

            return new UpdateItineraryPreferencesRequest(
                    intentionsPresent, parsedIntentions, isVisiblePresent, parsedVisible);
        }
    }
}
