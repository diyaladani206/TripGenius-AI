package com.tripgenius.backend.controller;

import com.tripgenius.backend.dto.WeatherResponse;
import com.tripgenius.backend.service.WeatherService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/weather")
public class WeatherController {

    private final WeatherService weatherService;

    public WeatherController(WeatherService weatherService) {
        this.weatherService = weatherService;
    }

    @GetMapping
    public WeatherResponse getWeather(@RequestParam(required = false) String city) {
        return weatherService.getCurrentWeather(city);
    }

    @ExceptionHandler(WeatherService.WeatherException.class)
    public ResponseEntity<Map<String, String>> handleWeatherException(WeatherService.WeatherException ex) {
        return ResponseEntity.status(ex.getStatus())
                .body(Map.of("message", ex.getMessage()));
    }
}
