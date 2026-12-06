package com.tripgenius.backend.dto;

public record WeatherResponse(
        String city,
        int temperature,
        String description,
        int humidity,
        int wind,
        String icon
) {
}
