/**
 * The contents of this file are subject to the license and copyright
 * detailed in the LICENSE and NOTICE files at the root of the source
 * tree and available online at
 *
 * http://www.dspace.org/license/
 */
package org.dspace.discovery.embedding;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.dspace.services.ConfigurationService;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Verifies the complete text and response mapping at the HTTP boundary.
 */
public class EmbeddingApiClientTest {

    private final MockWebServer server = new MockWebServer();
    private final EmbeddingApiClient client = new EmbeddingApiClient();

    @Before
    public void setUp() throws IOException {
        server.start();
        ConfigurationService configuration = mock(ConfigurationService.class);
        when(configuration.getIntProperty("embeddings.api.timeout.ms", 10_000)).thenReturn(5000);
        when(configuration.getIntProperty("embeddings.api.retry.max.attempts", 3)).thenReturn(2);
        when(configuration.getProperty("embeddings.vector.dimension")).thenReturn("2");
        when(configuration.getProperty("embeddings.encoding.format")).thenReturn("float");
        ReflectionTestUtils.setField(client, "configurationService", configuration);
        client.afterPropertiesSet();
    }

    @After
    public void tearDown() throws IOException {
        server.close();
    }

    @Test
    public void sendsCompleteInputAndOrdersVectorsByIndex() throws Exception {
        String longText = "Long model input with line breaks.\n".repeat(2000);
        server.enqueue(new MockResponse().setBody("""
                {"data":[{"index":1,"embedding":[0,1]},{"index":0,"embedding":[1,0]}]}
                """));

        assertEquals(List.of(List.of(1.0f, 0.0f), List.of(0.0f, 1.0f)), embed(List.of(longText, "Other field")));

        JsonNode request = new ObjectMapper().readTree(server.takeRequest(5, TimeUnit.SECONDS).getBody().readUtf8());
        assertEquals(2, request.path("input").size());
        assertEquals(longText, request.at("/input/0").asText());
        assertEquals("Other field", request.at("/input/1").asText());
        assertEquals(2, request.path("dimensions").asInt());
        assertEquals("float", request.path("encoding_format").asText());
    }

    @Test
    public void oversizedInputFailsWithoutResubmittingOrExposingText() throws Exception {
        String sourceText = "Example metadata that the provider echoes.".repeat(2000);
        server.enqueue(new MockResponse().setResponseCode(413).setBody(sourceText));
        server.enqueue(new MockResponse().setResponseCode(400)
                .setBody("the input length exceeds the context length: " + sourceText));

        for (int expectedRequests : List.of(1, 2)) {
            IOException error = assertThrows(IOException.class, () -> embed(List.of(sourceText)));
            assertTrue(error.getMessage().contains("model context limit"));
            assertFalse(error.getMessage().contains("Example metadata"));
            assertEquals(expectedRequests, server.getRequestCount());
        }
    }

    @Test
    public void transientProviderFailureStillRetries() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(503));
        server.enqueue(new MockResponse().setBody("{\"data\":[{\"embedding\":[1,0]}]}"));

        assertEquals(List.of(List.of(1.0f, 0.0f)), embed(List.of("Input")));
        assertEquals(2, server.getRequestCount());
    }

    @Test
    public void rejectsPartialBatchesAndInvalidVectorAssociations() {
        for (String data : List.of(
                "[{\"index\":0,\"embedding\":[1,0]}]",
                "[{\"index\":0,\"embedding\":[1,0]},{\"index\":0,\"embedding\":[0,1]}]",
                "[{\"index\":0,\"embedding\":[1,0]},{\"index\":1,\"embedding\":[1]}]")) {
            server.enqueue(new MockResponse().setBody("{\"data\":" + data + "}"));
            assertThrows(IOException.class, () -> embed(List.of("First", "Second")));
        }
    }

    private List<List<Float>> embed(List<String> texts) throws IOException, InterruptedException {
        return client.callEmbeddingAPI(texts, server.url("/v1/embeddings").toString(), "test-model", null);
    }
}
