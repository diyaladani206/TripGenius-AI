package com.tripgenius.backend.service;

import com.tripgenius.backend.controller.WeatherController;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class WeatherControllerTest {

    @Test
    void returnsMappedWeatherForValidCityWithoutExposingApiKey() throws Exception {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://api.openweathermap.org");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://api.openweathermap.org/data/2.5/weather?q=London&appid=test-secret-key&units=metric"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {
                          "name": "London",
                          "main": { "temp": 14.6, "humidity": 72 },
                          "weather": [{ "description": "scattered clouds", "icon": "03d" }],
                          "wind": { "speed": 5.0 }
                        }
                        """, MediaType.APPLICATION_JSON));

        WeatherService service = new WeatherService(builder.build(), "test-secret-key");
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new WeatherController(service)).build();

        mockMvc.perform(get("/api/weather").param("city", "London"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.city").value("London"))
                .andExpect(jsonPath("$.temperature").value(15))
                .andExpect(jsonPath("$.description").value("scattered clouds"))
                .andExpect(jsonPath("$.humidity").value(72))
                .andExpect(jsonPath("$.wind").value(18))
                .andExpect(jsonPath("$.icon").value("03d"))
                .andExpect(content().string(not(containsString("test-secret-key"))));

        server.verify();
    }

    @Test
    void returnsBadRequestWhenCityIsBlank() throws Exception {
        WeatherService service = new WeatherService(RestClient.create(), "test-secret-key");
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new WeatherController(service)).build();

        mockMvc.perform(get("/api/weather").param("city", "   "))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("City name is required."));
    }

    @Test
    void returnsServiceUnavailableWhenApiKeyMissing() throws Exception {
        WeatherService service = new WeatherService(RestClient.create(), "");
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new WeatherController(service)).build();

        mockMvc.perform(get("/api/weather").param("city", "London"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.message").value("Weather service is not configured."));
    }

    @Test
    void returnsNotFoundForUnknownCity() throws Exception {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://api.openweathermap.org");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://api.openweathermap.org/data/2.5/weather?q=NoSuchCityXYZ&appid=test-secret-key&units=metric"))
                .andRespond(withStatus(HttpStatus.NOT_FOUND));

        WeatherService service = new WeatherService(builder.build(), "test-secret-key");
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new WeatherController(service)).build();

        mockMvc.perform(get("/api/weather").param("city", "NoSuchCityXYZ"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Weather data not found for this destination."));
    }

    @Test
    void returnsBadGatewayWithoutLeakingKeyOnProviderError() throws Exception {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://api.openweathermap.org");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://api.openweathermap.org/data/2.5/weather?q=Paris&appid=test-secret-key&units=metric"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED));

        WeatherService service = new WeatherService(builder.build(), "test-secret-key");
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new WeatherController(service)).build();

        mockMvc.perform(get("/api/weather").param("city", "Paris"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.message").value("Weather provider request failed."))
                .andExpect(content().string(not(containsString("test-secret-key"))));
    }

    @Test
    void returnsGatewayTimeoutOnNetworkFailure() throws Exception {
        RestClient.Builder builder = RestClient.builder()
                .baseUrl("https://api.openweathermap.org")
                .requestFactory((uri, httpMethod) -> {
                    throw new ResourceAccessException("Connection timed out");
                });

        WeatherService service = new WeatherService(builder.build(), "test-secret-key");
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new WeatherController(service)).build();

        mockMvc.perform(get("/api/weather").param("city", "Tokyo"))
                .andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.message").value("Unable to reach the weather service."))
                .andExpect(content().string(not(containsString("test-secret-key"))));
    }
}
