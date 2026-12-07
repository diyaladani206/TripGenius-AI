package com.tripgenius.backend.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.genai.errors.ClientException;
import com.google.genai.errors.GenAiIOException;
import com.google.genai.errors.ServerException;
import com.tripgenius.backend.controller.TripController;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AIServiceTripControllerTest {

    private static final String SAMPLE_REQUEST = """
            {
              "destination": "Tokyo",
              "startDate": "2026-05-01",
              "endDate": "2026-05-02",
              "travelers": 2,
              "budget": 50000,
              "travelStyle": "Adventure"
            }
            """;

    @Test
    void returnsGeneratedItineraryWhenGeminiSucceeds() throws Exception {
        AIService aiService = new AIService(prompt -> """
                ```json
                [
                  {
                    "day": "Day 1",
                    "title": "Shibuya Arrival",
                    "activities": ["Activity 1", "Activity 2", "Activity 3", "Activity 4"]
                  }
                ]
                ```
                """);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new TripController(aiService, null)).build();

        mockMvc.perform(post("/api/trips/generate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(SAMPLE_REQUEST))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.destination").value("Tokyo"))
                .andExpect(jsonPath("$.travelStyle").value("Adventure"))
                .andExpect(jsonPath("$.travelers").value(2))
                .andExpect(jsonPath("$.itinerary[0].day").value("Day 1"))
                .andExpect(jsonPath("$.itinerary[0].title").value("Shibuya Arrival"));
    }

    @Test
    void returnsTooManyRequestsWithoutRetryingOnGemini429() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AIService aiService = new AIService(prompt -> {
            calls.incrementAndGet();
            throw new ClientException(429, "RESOURCE_EXHAUSTED", "Quota exceeded for key AIzaSecretTestKey");
        });
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new TripController(aiService, null)).build();

        mockMvc.perform(post("/api/trips/generate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(SAMPLE_REQUEST))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.message").value("AI request limit reached. Please try again later."))
                .andExpect(content().string(not(containsString("AIzaSecretTestKey"))));

        assertEquals(1, calls.get());
    }

    @Test
    void returnsServiceUnavailableOnGemini503() throws Exception {
        AIService aiService = new AIService(prompt -> {
            throw new ServerException(503, "UNAVAILABLE", "The model is overloaded.");
        });
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new TripController(aiService, null)).build();

        mockMvc.perform(post("/api/trips/generate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(SAMPLE_REQUEST))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.message").value("AI service is temporarily busy. Please try again shortly."));
    }

    @Test
    void logsGeminiErrorDetailsWithoutLeakingCredentialsOrPrompt() {
        Logger logger = (Logger) LoggerFactory.getLogger(AIService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            AIService apiErrorService = new AIService(prompt -> {
                throw new ServerException(
                        503,
                        "UNAVAILABLE",
                        "The model is overloaded; api_key=provider-key-value; "
                                + "Authorization: Bearer bearer-secret; echoed=AIzaSecretTestKey123456789"
                );
            });
            AIService.AIServiceException apiException = assertThrows(
                    AIService.AIServiceException.class,
                    () -> apiErrorService.generateItinerary(
                            "DoNotLogDestination", "2026-05-01", "2026-05-02", 2, 50000, "Adventure"
                    )
            );

            AIService networkErrorService = new AIService(prompt -> {
                throw new GenAiIOException(
                        "Failed to execute HTTP request.",
                        new IOException("Connection failed; api_key=network-secret")
                );
            });
            AIService.AIServiceException networkException = assertThrows(
                    AIService.AIServiceException.class,
                    () -> networkErrorService.generateItinerary(
                            "DoNotLogDestination", "2026-05-01", "2026-05-02", 2, 50000, "Adventure"
                    )
            );

            String logs = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .collect(Collectors.joining("\n"));

            assertEquals(503, apiException.getStatus().value());
            assertEquals(503, networkException.getStatus().value());
            assertTrue(logs.contains("httpStatus=503"));
            assertTrue(logs.contains("status=UNAVAILABLE"));
            assertTrue(logs.contains("The model is overloaded"));
            assertTrue(logs.contains("api_key=[REDACTED]"));
            assertTrue(logs.contains("Authorization: [REDACTED]"));
            assertTrue(logs.contains("causeMessage=Connection failed; api_key=[REDACTED]"));
            assertFalse(logs.contains("provider-key-value"));
            assertFalse(logs.contains("bearer-secret"));
            assertFalse(logs.contains("AIzaSecretTestKey123456789"));
            assertFalse(logs.contains("network-secret"));
            assertFalse(logs.contains("DoNotLogDestination"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void returnsGatewayTimeoutOnSocketTimeout() throws Exception {
        AIService aiService = new AIService(prompt -> {
            throw new GenAiIOException("Failed to execute HTTP request.", new SocketTimeoutException("Read timed out"));
        });
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new TripController(aiService, null)).build();

        mockMvc.perform(post("/api/trips/generate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(SAMPLE_REQUEST))
                .andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.message").value("AI request timed out. Please try again."));
    }

    @Test
    void returnsGatewayTimeoutOnOkHttpCallTimeout() throws Exception {
        AIService aiService = new AIService(prompt -> {
            throw new GenAiIOException("Failed to execute HTTP request.", new InterruptedIOException("timeout"));
        });
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new TripController(aiService, null)).build();

        mockMvc.perform(post("/api/trips/generate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(SAMPLE_REQUEST))
                .andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.message").value("AI request timed out. Please try again."));
    }
}
