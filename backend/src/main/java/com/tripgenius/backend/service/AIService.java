package com.tripgenius.backend.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.genai.Client;
import com.google.genai.errors.ApiException;
import com.google.genai.errors.GenAiIOException;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.HttpRetryOptions;
import com.tripgenius.backend.dto.ItineraryResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeoutException;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

@Service
public class AIService {

    private static final Logger log = LoggerFactory.getLogger(AIService.class);
    private static final String MODEL_NAME = "gemini-3.5-flash-lite";
    private static final int REQUEST_TIMEOUT_MS = 30_000;
    private static final int MAX_ERROR_MESSAGE_LENGTH = 500;
    private static final Pattern API_KEY_PATTERN = Pattern.compile("AIza[0-9A-Za-z_-]{8,}");
    private static final Pattern AUTHORIZATION_PATTERN = Pattern.compile(
            "(?i)(authorization\\s*[:=]\\s*)(?:(?:bearer|basic)\\s+)?[^\\s,;]+");
    private static final Pattern CREDENTIAL_PATTERN = Pattern.compile(
            "(?i)([\"']?(?:x-goog-api-key|x-api-key|api[_-]?key|key|access[_-]?token|password|client[_-]?secret)[\"']?\\s*[:=]\\s*)(\"[^\"]*\"|'[^']*'|[^\\s,;&]+)");

    private final UnaryOperator<String> contentGenerator;
    private final ObjectMapper objectMapper;

    @Autowired
    public AIService() {
        HttpOptions httpOptions = HttpOptions.builder()
                .timeout(REQUEST_TIMEOUT_MS)
                .retryOptions(HttpRetryOptions.builder().attempts(1).build())
                .build();
        Client client = Client.builder()
                .httpOptions(httpOptions)
                .build();

        this.contentGenerator = prompt -> {
            GenerateContentResponse response =
                    client.models.generateContent(MODEL_NAME, prompt, null);
            return response != null ? response.text() : null;
        };
        this.objectMapper = new ObjectMapper();
    }

    AIService(UnaryOperator<String> contentGenerator) {
        this.contentGenerator = contentGenerator;
        this.objectMapper = new ObjectMapper();
    }

    public List<ItineraryResponse.DayPlan> generateItinerary(
            String destination,
            String startDate,
            String endDate,
            int travelers,
            double budget,
            String travelStyle) {

        String prompt = """
                You are TripGenius AI, an expert travel planner.

                Create a personalized day-by-day travel itinerary.

                Trip information:

                Destination: %s
                Start Date: %s
                End Date: %s
                Number of Travelers: %d
                Budget: ₹%.0f
                Travel Style: %s

                IMPORTANT:
                Calculate the exact number of days from the start date
                and end date.

                Create exactly one itinerary object for every day.

                Each day must contain:
                - day
                - title
                - activities

                The activities field must contain exactly 4 activities.

                Consider:
                - destination
                - budget
                - number of travelers
                - travel style
                - realistic sightseeing
                - local food
                - practical travel activities

                Return ONLY valid JSON.

                Do NOT use markdown.
                Do NOT use ```json.
                Do NOT add explanations before or after the JSON.

                JSON format:

                [
                  {
                    "day": "Day 1",
                    "title": "Arrival & Exploration",
                    "activities": [
                      "Activity 1",
                      "Activity 2",
                      "Activity 3",
                      "Activity 4"
                    ]
                  }
                ]
                """.formatted(
                destination,
                startDate,
                endDate,
                travelers,
                budget,
                travelStyle
        );

        String aiResponse;
        try {
            aiResponse = contentGenerator.apply(prompt);
        } catch (ApiException ex) {
            throw mapApiException(ex);
        } catch (GenAiIOException ex) {
            throw mapIoException(ex);
        } catch (RuntimeException ex) {
            if (isTimeoutException(ex)) {
                log.warn("Gemini request timed out");
                throw new AIServiceException(
                        HttpStatus.GATEWAY_TIMEOUT,
                        "AI request timed out. Please try again."
                );
            }
            log.warn("Unexpected Gemini client failure: {}", ex.getClass().getSimpleName());
            throw new AIServiceException(
                    HttpStatus.BAD_GATEWAY,
                    "Unable to generate itinerary right now. Please try again later."
            );
        }

        if (aiResponse == null || aiResponse.isBlank()) {
            throw new AIServiceException(
                    HttpStatus.BAD_GATEWAY,
                    "Unable to generate itinerary right now. Please try again later."
            );
        }

        try {
            // Remove markdown code fences if Gemini accidentally adds them
            aiResponse = aiResponse
                    .replace("```json", "")
                    .replace("```", "")
                    .trim();

            return objectMapper.readValue(
                    aiResponse,
                    new TypeReference<List<ItineraryResponse.DayPlan>>() {}
            );
        } catch (Exception e) {
            log.warn("Failed to parse Gemini itinerary JSON: {}", e.getClass().getSimpleName());
            throw new AIServiceException(
                    HttpStatus.BAD_GATEWAY,
                    "Unable to generate itinerary right now. Please try again later."
            );
        }
    }

    private AIServiceException mapApiException(ApiException ex) {
        int statusCode = ex.code();
        log.warn(
                "Gemini API error type={} httpStatus={} status={} message={}",
                ex.getClass().getSimpleName(),
                statusCode,
                ex.status(),
                sanitizeErrorMessage(ex.message())
        );

        if (statusCode == HttpStatus.TOO_MANY_REQUESTS.value()) {
            return new AIServiceException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "AI request limit reached. Please try again later."
            );
        }
        if (statusCode == HttpStatus.SERVICE_UNAVAILABLE.value()) {
            return new AIServiceException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "AI service is temporarily busy. Please try again shortly."
            );
        }
        if (statusCode == HttpStatus.GATEWAY_TIMEOUT.value()) {
            return new AIServiceException(
                    HttpStatus.GATEWAY_TIMEOUT,
                    "AI request timed out. Please try again."
            );
        }
        return new AIServiceException(
                HttpStatus.BAD_GATEWAY,
                "Unable to generate itinerary right now. Please try again later."
        );
    }

    private AIServiceException mapIoException(GenAiIOException ex) {
        if (isTimeoutException(ex)) {
            log.warn("Gemini network call timed out");
            return new AIServiceException(
                    HttpStatus.GATEWAY_TIMEOUT,
                    "AI request timed out. Please try again."
            );
        }
        Throwable cause = ex.getCause();
        log.warn(
                "Gemini network failure type={} causeType={} causeMessage={}",
                ex.getClass().getSimpleName(),
                cause != null ? cause.getClass().getSimpleName() : "none",
                sanitizeErrorMessage(cause != null ? cause.getMessage() : ex.getMessage())
        );
        return new AIServiceException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "AI service is temporarily busy. Please try again shortly."
        );
    }

    private String sanitizeErrorMessage(String message) {
        if (message == null || message.isBlank()) {
            return "[no provider message]";
        }

        String sanitized = message
                .replaceAll("\\p{Cntrl}", " ")
                .replaceAll("\\s+", " ");
        sanitized = AUTHORIZATION_PATTERN.matcher(sanitized).replaceAll("$1[REDACTED]");
        sanitized = CREDENTIAL_PATTERN.matcher(sanitized).replaceAll("$1[REDACTED]");
        sanitized = API_KEY_PATTERN.matcher(sanitized).replaceAll("[REDACTED]");

        if (sanitized.length() > MAX_ERROR_MESSAGE_LENGTH) {
            return sanitized.substring(0, MAX_ERROR_MESSAGE_LENGTH) + "...";
        }
        return sanitized;
    }

    private boolean isTimeoutException(Throwable throwable) {
        Throwable current = throwable;
        for (int depth = 0; current != null && depth < 10; depth++) {
            if (current instanceof SocketTimeoutException || current instanceof TimeoutException) {
                return true;
            }
            if (current instanceof InterruptedIOException) {
                String message = current.getMessage();
                if (message != null && message.toLowerCase(Locale.ROOT).contains("timeout")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    public static class AIServiceException extends RuntimeException {
        private final HttpStatus status;

        public AIServiceException(HttpStatus status, String message) {
            super(message);
            this.status = status;
        }

        public HttpStatus getStatus() {
            return status;
        }
    }
}
