/**
 * The contents of this file are subject to the license and copyright
 * detailed in the LICENSE and NOTICE files at the root of the source
 * tree and available online at
 *
 * http://www.dspace.org/license/
 */
package org.dspace.discovery.embedding;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.dspace.discovery.embedding.models.EmbeddingData;
import org.dspace.discovery.embedding.models.EmbeddingRequest;
import org.dspace.discovery.embedding.models.EmbeddingResponse;
import org.dspace.services.ConfigurationService;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Low-level API client for embedding generation with retry/backoff behavior.
 */
@Service
public class EmbeddingApiClient implements InitializingBean {

    private static final Logger log = LogManager.getLogger(EmbeddingApiClient.class);

    private static final String MODEL = "embeddings.model";
    private static final String ENCODING_FORMAT = "embeddings.encoding.format";
    private static final String TIMEOUT_MS = "embeddings.api.timeout.ms";
    private static final String RETRY_MAX_ATTEMPTS = "embeddings.api.retry.max.attempts";
    private static final String RETRY_DELAY_MS = "embeddings.api.retry.delay.ms";
    private static final String VECTOR_DIMENSION = "embeddings.vector.dimension";

    private static final int DEFAULT_TIMEOUT_MS = 10_000;
    private static final int DEFAULT_RETRY_MAX_ATTEMPTS = 3;
    private static final int DEFAULT_RETRY_DELAY_MS = 500;
    private static final Pattern CONTEXT_LIMIT = Pattern.compile(
            "context[_ ](?:length|window)|too many (?:input )?tokens|input (?:is )?too long|"
                    + "maximum (?:number of )?(?:input )?tokens|token limit",
            Pattern.CASE_INSENSITIVE);

    @Autowired(required = true)
    private ConfigurationService configurationService;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private HttpClient httpClient;

    @Override
    public void afterPropertiesSet() {
        int timeoutMs = configurationService.getIntProperty(
                TIMEOUT_MS,
                DEFAULT_TIMEOUT_MS);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(timeoutMs))
            .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    public List<List<Float>> callEmbeddingAPI(List<String> texts, String apiUrl, String model, String apiKey)
            throws IOException, InterruptedException {

        if (texts == null || texts.isEmpty()) {
            return Collections.emptyList();
        }
        if (StringUtils.isBlank(model)) {
            model = configurationService.getProperty(MODEL);
        }
        model = StringUtils.trimToNull(model);

        Integer expectedDimension = getConfiguredVectorDimension();
        String encodingFormat = getConfiguredVectorEncodingFormat();

        apiUrl = StringUtils.trimToNull(apiUrl);

        if (StringUtils.isBlank(apiUrl) || StringUtils.isBlank(model)) {
            return Collections.emptyList();
        }

        int timeoutMs = configurationService.getIntProperty(
                TIMEOUT_MS,
                DEFAULT_TIMEOUT_MS);
        int retryMaxAttempts = Math.max(1, configurationService.getIntProperty(
                RETRY_MAX_ATTEMPTS,
                DEFAULT_RETRY_MAX_ATTEMPTS));
        int retryDelayMs = Math.max(0, configurationService.getIntProperty(
                RETRY_DELAY_MS,
                DEFAULT_RETRY_DELAY_MS));

        EmbeddingRequest requestPayload = new EmbeddingRequest(
                texts,
                model,
                expectedDimension,
                encodingFormat);

        String requestBody = objectMapper.writeValueAsString(requestPayload);

        HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                .uri(URI.create(apiUrl))
            .version(HttpClient.Version.HTTP_1_1)
            .header("Content-Type", "application/json; charset=UTF-8")
            .header("Accept", "application/json")
                .timeout(Duration.ofMillis(timeoutMs))
            .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8));

        if (StringUtils.isNotBlank(apiKey)) {
            requestBuilder.header("Authorization", "Bearer " + apiKey);
        }

        HttpRequest request = requestBuilder.build();

        HttpResponse<String> response = null;
        IOException lastIOException = null;
        for (int attempt = 1; attempt <= retryMaxAttempts; attempt++) {
            try {
                response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            } catch (IOException ioException) {
                lastIOException = ioException;
                if (attempt >= retryMaxAttempts) {
                    throw ioException;
                }
                log.warn("Embedding API IO failure on attempt {}/{}. Retrying in {} ms.",
                        attempt, retryMaxAttempts, getBackoffDelayMs(retryDelayMs, attempt), ioException);
                sleepBeforeRetry(retryDelayMs, attempt);
                continue;
            }

            int statusCode = response.statusCode();
            if (statusCode >= 200 && statusCode < 300) {
                break;
            }

            if (statusCode == 413 || ((statusCode == 400 || statusCode == 422)
                    && CONTEXT_LIMIT.matcher(response.body()).find())) {
                throw new IOException("Embedding API rejected the complete input because it exceeded the provider "
                        + "request size or model context limit (HTTP " + statusCode + ")");
            }

            if (isRetryableStatus(statusCode) && attempt < retryMaxAttempts) {
                log.warn("Embedding API returned status {} on attempt {}/{}. Retrying in {} ms.",
                        statusCode, attempt, retryMaxAttempts, getBackoffDelayMs(retryDelayMs, attempt));
                sleepBeforeRetry(retryDelayMs, attempt);
                continue;
            }

            // Provider errors may echo the submitted metadata.
            throw new IOException("Embedding API request failed (HTTP " + statusCode + ")");
        }

        if (response == null) {
            throw new IOException("Embedding API request failed after retries.", lastIOException);
        }

        EmbeddingResponse embeddingResponse;
        try {
            embeddingResponse = objectMapper.readValue(response.body(), EmbeddingResponse.class);
        } catch (JsonProcessingException e) {
            throw new IOException("Embedding API returned an invalid embedding response");
        }
        List<EmbeddingData> data = embeddingResponse == null ? null : embeddingResponse.data();
        if (data == null || data.size() != texts.size() || data.stream().anyMatch(item -> item == null)) {
            throw new IOException("Embedding API must return one vector per input (expected " + texts.size() + ")");
        }

        // OpenAI-compatible providers can return results out of order. Also accept providers
        // that omit every index and return results in request order.
        boolean indexed = data.stream().anyMatch(item -> item.index() != null);
        List<List<Float>> vectors = new ArrayList<>(Collections.nCopies(data.size(), null));
        for (int position = 0; position < data.size(); position++) {
            EmbeddingData item = data.get(position);
            Integer index = indexed ? item.index() : Integer.valueOf(position);
            if (index == null || index < 0 || index >= data.size() || vectors.get(index) != null) {
                throw new IOException("Embedding API returned invalid or duplicate input indices");
            }
            List<Float> vector = item.embedding();

            if (vector == null || vector.isEmpty()) {
                throw new IOException("Embedding vector is empty.");
            }

            if (expectedDimension != null &&
                    vector.size() != expectedDimension) {

                throw new IOException("""
                        Embedding dimension mismatch.
                        Expected: %d
                        Received: %d
                        """.formatted(
                        expectedDimension,
                        vector.size()));
            }

            vectors.set(index, List.copyOf(vector));
        }

        return List.copyOf(vectors);
    }

    private Integer getConfiguredVectorDimension() {
        String configuredDimension = configurationService.getProperty(VECTOR_DIMENSION);
        if (StringUtils.isBlank(configuredDimension)) {
            return null;
        }

        int parsedDimension;
        try {
            parsedDimension = Integer.parseInt(configuredDimension.trim());
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException(
                    "Invalid value for " + VECTOR_DIMENSION + ": " + configuredDimension,
                    exception);
        }

        if (parsedDimension <= 0) {
            log.warn("{} must be greater than zero. Current value: {}. Dimension will be omitted.",
                    VECTOR_DIMENSION,
                    configuredDimension);
            return null;
        }

        return parsedDimension;
    }

    private String getConfiguredVectorEncodingFormat() {
        String configuredFormat = configurationService.getProperty(ENCODING_FORMAT);
        if (StringUtils.isBlank(configuredFormat)) {
            return null;
        }
        return configuredFormat.trim();
    }

    private boolean isRetryableStatus(int statusCode) {
        return statusCode >= 404;
    }

    private void sleepBeforeRetry(int baseDelayMs, int attempt) throws InterruptedException {
        long delayMs = getBackoffDelayMs(baseDelayMs, attempt);
        if (delayMs > 0) {
            Thread.sleep(delayMs);
        }
    }

    private long getBackoffDelayMs(int baseDelayMs, int attempt) {
        long multiplier = 1L << Math.max(0, attempt - 1);
        long delayMs = (long) baseDelayMs * multiplier;
        return Math.min(delayMs, 30_000L);
    }
}
