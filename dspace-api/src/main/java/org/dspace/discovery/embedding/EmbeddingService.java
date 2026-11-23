/**
 * The contents of this file are subject to the license and copyright
 * detailed in the LICENSE and NOTICE files at the root of the source
 * tree and available online at
 * <p>
 * http://www.dspace.org/license/
 */
package org.dspace.discovery.embedding;

import java.io.IOException;
import java.text.Normalizer;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.dspace.discovery.VectorConstants;
import org.dspace.services.ConfigurationService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * OpenAI-compatible embeddings client for semantic indexing/search.
 */
@Service
public class EmbeddingService {

    private static final Logger log = LogManager.getLogger(EmbeddingService.class);

    private static final String QUERY_TEMPLATE_PROPERTY = "embeddings.search.query.template";
    private static final String QUERY_PLACEHOLDER = "{query}";

    private static final Pattern LINE_BREAKS = Pattern.compile("[\\n\\r]+");
    private static final Pattern MULTIPLE_SPACES = Pattern.compile("\\s+");
    private static final Pattern HYPHENATED_LINE_BREAK = Pattern.compile("-\\s*\\n\\s*");

    @Autowired(required = true)
    private EmbeddingApiClient embeddingApiClient;

    @Autowired(required = true)
    private ConfigurationService configurationService;

    /**
     * Embeds a normalized Discovery query using the search endpoint and optional query template.
     */
    public List<Float> embedQuery(String query) throws IOException, InterruptedException {
        String template = configurationService.getProperty(QUERY_TEMPLATE_PROPERTY, "");
        String input = query;
        if (!template.isBlank()) {
            if (!template.contains(QUERY_PLACEHOLDER)) {
                throw new IllegalArgumentException(QUERY_TEMPLATE_PROPERTY + " must contain " + QUERY_PLACEHOLDER);
            }
            input = template.replace(QUERY_PLACEHOLDER, query);
        }

        return embed(input, configurationService.getProperty(VectorConstants.API_URL_SEARCH_PROPERTY),
                configurationService.getProperty(VectorConstants.MODEL_PROPERTY),
                configurationService.getProperty(VectorConstants.API_KEY_SEARCH_PROPERTY));
    }

    public List<Float> embed(String text, String apiUrlProperty, String modelProperty, String apiKeyProperty)
            throws IOException, InterruptedException {
        List<List<Float>> embeddings = embed(List.of(text), apiUrlProperty, modelProperty, apiKeyProperty);

        if (embeddings.isEmpty()) {
            return Collections.emptyList();
        }

        return embeddings.get(0);

    }

    public List<List<Float>> embed(List<String> texts, String apiUrlProperty, String modelProperty,
            String apiKeyProperty)
            throws IOException, InterruptedException {
        if (texts != null && log.isInfoEnabled()
                && configurationService.getBooleanProperty("embeddings.log.inputs", false)) {
            for (String text : texts) {
                log.info("Embedding input [apiUrlProperty={}, modelProperty={}, text={}]",
                        apiUrlProperty, modelProperty, text);
            }
        }
        return embeddingApiClient.callEmbeddingAPI(texts, apiUrlProperty, modelProperty, apiKeyProperty);
    }

    /**
     * Preserves the existing normalization of Discovery search terms for the embedding provider.
     */
    public static String normalizeQuery(String input) {
        if (input == null || input.isBlank()) {
            return "";
        }

        String normalized = input.trim();

        // Join words split by hyphen + line break
        // Example: "multi-\nlingual" -> "multilingual"
        normalized = HYPHENATED_LINE_BREAK.matcher(normalized).replaceAll("");

        // Lowercase normalization
        normalized = normalized.toLowerCase(Locale.ROOT);

        // Replace remaining line breaks with spaces
        normalized = LINE_BREAKS.matcher(normalized).replaceAll(" ");

        // Collapse multiple spaces/tabs/newlines
        normalized = MULTIPLE_SPACES.matcher(normalized).replaceAll(" ");

        // Unicode normalization (ensures canonical representation)
        normalized = Normalizer.normalize(normalized, Normalizer.Form.NFC);

        return normalized;
    }

}
