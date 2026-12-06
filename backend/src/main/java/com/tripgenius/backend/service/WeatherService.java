package com.tripgenius.backend.service;

import com.tripgenius.backend.dto.WeatherResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.util.List;
import java.util.Map;

@Service
public class WeatherService {

    private static final Logger log = LoggerFactory.getLogger(WeatherService.class);
    private static final String OPEN_WEATHER_BASE_URL = "https://api.openweathermap.org";

    private final RestClient restClient;
    private final String apiKey;

    @Autowired
    public WeatherService(
            RestClient.Builder restClientBuilder,
            @Value("${app.weather.api-key:}") String apiKey) {
        this(buildRestClient(restClientBuilder), apiKey);
    }

    WeatherService(RestClient restClient, String apiKey) {
        this.restClient = restClient;
        this.apiKey = apiKey != null ? apiKey.trim() : "";
    }

    private static RestClient buildRestClient(RestClient.Builder restClientBuilder) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(5));
        requestFactory.setReadTimeout(Duration.ofSeconds(8));

        return restClientBuilder
                .baseUrl(OPEN_WEATHER_BASE_URL)
                .requestFactory(requestFactory)
                .build();
    }

    public WeatherResponse getCurrentWeather(String city) {
        String trimmedCity = city != null ? city.trim() : "";
        if (trimmedCity.isEmpty()) {
            throw new WeatherException(HttpStatus.BAD_REQUEST, "City name is required.");
        }
        if (apiKey.isEmpty()) {
            throw new WeatherException(HttpStatus.SERVICE_UNAVAILABLE, "Weather service is not configured.");
        }

        Map<String, Object> body;
        try {
            body = restClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .path("/data/2.5/weather")
                            .queryParam("q", trimmedCity)
                            .queryParam("appid", apiKey)
                            .queryParam("units", "metric")
                            .build())
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
        } catch (HttpClientErrorException.NotFound ex) {
            throw new WeatherException(HttpStatus.NOT_FOUND, "Weather data not found for this destination.");
        } catch (HttpClientErrorException ex) {
            log.warn("OpenWeatherMap client error status={}", ex.getStatusCode().value());
            if (ex.getStatusCode() == HttpStatus.BAD_REQUEST) {
                throw new WeatherException(HttpStatus.BAD_REQUEST, "Invalid destination for weather lookup.");
            }
            throw new WeatherException(HttpStatus.BAD_GATEWAY, "Weather provider request failed.");
        } catch (HttpServerErrorException ex) {
            log.warn("OpenWeatherMap server error status={}", ex.getStatusCode().value());
            throw new WeatherException(HttpStatus.BAD_GATEWAY, "Weather provider is currently unavailable.");
        } catch (ResourceAccessException ex) {
            log.warn("OpenWeatherMap network failure: {}", ex.getClass().getSimpleName());
            throw new WeatherException(HttpStatus.GATEWAY_TIMEOUT, "Unable to reach the weather service.");
        } catch (RestClientException ex) {
            log.warn("OpenWeatherMap unexpected client error: {}", ex.getClass().getSimpleName());
            throw new WeatherException(HttpStatus.BAD_GATEWAY, "Weather data could not be loaded.");
        }

        return mapResponse(body, trimmedCity);
    }

    @SuppressWarnings("unchecked")
    private WeatherResponse mapResponse(Map<String, Object> body, String fallbackCity) {
        if (body == null) {
            throw new WeatherException(HttpStatus.BAD_GATEWAY, "Invalid response from weather provider.");
        }

        Object mainObj = body.get("main");
        Object weatherObj = body.get("weather");
        if (!(mainObj instanceof Map<?, ?> mainMap)
                || !(weatherObj instanceof List<?> weatherList)
                || weatherList.isEmpty()
                || !(weatherList.get(0) instanceof Map<?, ?> firstWeather)) {
            throw new WeatherException(HttpStatus.BAD_GATEWAY, "Invalid response from weather provider.");
        }

        Object tempObj = mainMap.get("temp");
        Object humidityObj = mainMap.get("humidity");
        Object descriptionObj = firstWeather.get("description");
        Object iconObj = firstWeather.get("icon");
        if (!(tempObj instanceof Number temp)
                || !(humidityObj instanceof Number humidity)
                || !(descriptionObj instanceof String description)
                || !(iconObj instanceof String icon)) {
            throw new WeatherException(HttpStatus.BAD_GATEWAY, "Invalid response from weather provider.");
        }

        double windSpeedMetersPerSec = 0.0;
        if (body.get("wind") instanceof Map<?, ?> windMap && windMap.get("speed") instanceof Number speed) {
            windSpeedMetersPerSec = speed.doubleValue();
        }

        String resolvedCity = body.get("name") instanceof String name && !name.isBlank()
                ? name
                : fallbackCity;

        return new WeatherResponse(
                resolvedCity,
                (int) Math.round(temp.doubleValue()),
                description,
                humidity.intValue(),
                (int) Math.round(windSpeedMetersPerSec * 3.6),
                icon
        );
    }

    public static class WeatherException extends RuntimeException {
        private final HttpStatus status;

        public WeatherException(HttpStatus status, String message) {
            super(message);
            this.status = status;
        }

        public HttpStatus getStatus() {
            return status;
        }
    }
}
