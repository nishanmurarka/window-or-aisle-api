package com.windoworaisle.api.itinerary;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(oneOf = {TravellerSummary.class})
public sealed interface TravellerView permits TravellerSummary {}
