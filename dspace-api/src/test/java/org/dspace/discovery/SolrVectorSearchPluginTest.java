/**
 * The contents of this file are subject to the license and copyright
 * detailed in the LICENSE and NOTICE files at the root of the source
 * tree and available online at
 *
 * http://www.dspace.org/license/
 */
package org.dspace.discovery;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.solr.client.solrj.SolrQuery;
import org.dspace.discovery.embedding.EmbeddingApiClient;
import org.dspace.discovery.embedding.EmbeddingService;
import org.dspace.services.ConfigurationService;
import org.junit.Before;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Tests vector field selection and request construction for both Discovery search modes.
 */
public class SolrVectorSearchPluginTest {

    private static final String QUERY_TEMPLATE_PROPERTY = "embeddings.search.query.template";

    private final ConfigurationService configuration = mock(ConfigurationService.class);
    private final EmbeddingApiClient embeddingApiClient = mock(EmbeddingApiClient.class);
    private final SolrSemanticSearchPlugin semantic = new SolrSemanticSearchPlugin();
    private final SolrHybridSearchPlugin hybrid = new SolrHybridSearchPlugin();

    @Before
    public void setUp() throws Exception {
        when(configuration.getBooleanProperty(VectorConstants.SEMANTIC_SEARCH_ENABLED_PROPERTY, false))
                .thenReturn(true);
        when(configuration.getBooleanProperty(VectorConstants.HYBRID_SEARCH_ENABLED_PROPERTY, false))
                .thenReturn(true);
        when(configuration.getIntProperty(VectorConstants.SEARCH_TOP_K_PROPERTY, 10)).thenReturn(13);
        when(configuration.getIntProperty("embeddings.hybrid.topK", 13)).thenReturn(17);
        when(configuration.getIntProperty("embeddings.hybrid.rrf.k", 60)).thenReturn(42);
        when(configuration.getPropertyAsType("embeddings.search.min.return", 0.7d)).thenReturn(0.76d);
        when(configuration.getProperty("embeddings.indexing.combined.format", "concat")).thenReturn("concat");
        when(configuration.getProperty("embeddings.indexing.combined.separator", " | ")).thenReturn(" | ");
        when(configuration.getProperty(QUERY_TEMPLATE_PROPERTY, "")).thenReturn("");
        when(embeddingApiClient.callEmbeddingAPI(List.of("search text"), null, null, null))
                .thenReturn(List.of(List.of(1.0f, 0.0f)));

        EmbeddingService embeddings = new EmbeddingService();
        ReflectionTestUtils.setField(embeddings, "configurationService", configuration);
        ReflectionTestUtils.setField(embeddings, "embeddingApiClient", embeddingApiClient);
        for (SolrServiceSearchPlugin plugin : List.of(semantic, hybrid)) {
            ReflectionTestUtils.setField(plugin, "configurationService", configuration);
            ReflectionTestUtils.setField(plugin, "embeddingService", embeddings);
        }
    }

    @Test
    public void semanticUsesBothParsersAcrossStrategies() throws Exception {
        for (String strategy : List.of("single", "combined", "multiple")) {
            configure(strategy);
            boolean multiple = strategy.equals("multiple");
            String field = multiple ? "vector_multivalued" : "vector";
            for (String parser : List.of("knn", "vectorSimilarity")) {
                setParser(parser);
                SolrQuery query = search(semantic, "semantic");
                String vectorQuery = query.getQuery();
                if (multiple) {
                    assertEquals("{!parent which=$allParents score=max v=$children.q}", vectorQuery);
                    assertEquals(VectorConstants.PARENT_WHICH_QUERY, query.get("allParents"));
                    vectorQuery = query.get("children.q");
                }
                String params = parser.equals("knn") ? " topK=13" : " minReturn=0.76";
                if (multiple && parser.equals("knn")) {
                    params += " childrenOf=$allParents";
                }
                assertEquals("{!" + parser + " f=" + field + params + "}[1.0,0.0]", vectorQuery);
                assertEquals("search text", query.get(VectorConstants.HIGHLIGHT_QUERY_PARAM));
                assertTrue(query.getFields().contains("score"));
            }
        }
    }

    @Test
    public void hybridKeepsLexicalRankingAndRrfWithBothParsersAcrossStrategies() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        for (String strategy : List.of("single", "combined", "multiple")) {
            configure(strategy);
            boolean multiple = strategy.equals("multiple");
            String field = multiple ? "vector_multivalued" : "vector";
            for (String parser : List.of("knn", "vectorSimilarity")) {
                setParser(parser);
                SolrQuery query = search(hybrid, "hybrid");
                assertEquals("true", query.get(SolrHybridSearchPlugin.HYBRID_SEARCH_REQUEST_PARAM));
                JsonNode combined = mapper.readTree(query.get(SolrHybridSearchPlugin.HYBRID_SEARCH_JSON_PARAM));
                assertEquals("Search Text", combined.at("/queries/lexical/lucene/query").asText());
                assertEquals("rrf", combined.at("/params/combiner.algorithm").asText());
                assertEquals(42, combined.at("/params/combiner.rrf.k").asInt());
                assertEquals("search.resourcetype:2", combined.at("/filter/0").asText());

                JsonNode vector = combined.at("/queries/vector");
                if (multiple) {
                    assertEquals("max", vector.at("/parent/score").asText());
                    assertEquals(VectorConstants.PARENT_WHICH_QUERY, vector.at("/parent/which").asText());
                    vector = vector.at("/parent/query");
                }
                if (parser.equals("knn")) {
                    assertEquals(field, vector.at("/knn/f").asText());
                    assertEquals(17, vector.at("/knn/topK").asInt());
                    assertEquals("[1.0,0.0]", vector.at("/knn/query").asText());
                    if (multiple) {
                        assertEquals(VectorConstants.PARENT_WHICH_QUERY, vector.at("/knn/childrenOf").asText());
                    }
                } else {
                    assertEquals("{!vectorSimilarity f=" + field + " minReturn=0.76}[1.0,0.0]",
                            vector.at("/lucene/query").asText());
                }
            }
        }
    }

    @Test
    public void queryTemplateFormatsOnlyTheEmbeddingInputInBothSearchModes() throws Exception {
        configure("single");
        setParser("knn");
        when(configuration.getProperty(QUERY_TEMPLATE_PROPERTY, ""))
                .thenReturn("task: search result | query: {query}");
        when(embeddingApiClient.callEmbeddingAPI(List.of("task: search result | query: search text"), null, null, null))
                .thenReturn(List.of(List.of(0.0f, 1.0f)));

        SolrQuery semanticQuery = search(semantic, "semantic");
        assertEquals("{!knn f=vector topK=13}[0.0,1.0]", semanticQuery.getQuery());
        assertEquals("search text", semanticQuery.get(VectorConstants.HIGHLIGHT_QUERY_PARAM));

        SolrQuery hybridQuery = search(hybrid, "hybrid");
        JsonNode combined = new ObjectMapper()
                .readTree(hybridQuery.get(SolrHybridSearchPlugin.HYBRID_SEARCH_JSON_PARAM));
        assertEquals("[0.0,1.0]", combined.at("/queries/vector/knn/query").asText());
        assertEquals("Search Text", combined.at("/queries/lexical/lucene/query").asText());
        assertEquals("search text", hybridQuery.get(VectorConstants.HIGHLIGHT_QUERY_PARAM));
    }

    @Test
    public void queryTemplateSkipsEmptyAndMatchAllQueries() throws Exception {
        when(configuration.getProperty(QUERY_TEMPLATE_PROPERTY, ""))
                .thenReturn("task: search result | query: {query}");
        for (String text : List.of(" ", "*:*")) {
            assertEquals(text, search(semantic, "semantic", text).getQuery());
            assertEquals(text, search(hybrid, "hybrid", text).getQuery());
        }
        verifyNoInteractions(embeddingApiClient);
    }

    @Test
    public void queryTemplateWithoutPlaceholderFallsBackToLexicalSearch() throws Exception {
        when(configuration.getProperty(QUERY_TEMPLATE_PROPERTY, "")).thenReturn("task: search result | query:");
        assertEquals("Search Text", search(semantic, "semantic").getQuery());
        SolrQuery hybridQuery = search(hybrid, "hybrid");
        assertEquals("Search Text", hybridQuery.getQuery());
        assertNull(hybridQuery.get(SolrHybridSearchPlugin.HYBRID_SEARCH_JSON_PARAM));
        verifyNoInteractions(embeddingApiClient);
    }

    @Test
    public void providerFailureLeavesLexicalQueriesAvailable() throws Exception {
        configure("multiple");
        when(embeddingApiClient.callEmbeddingAPI(List.of("search text"), null, null, null))
                .thenThrow(new IOException("Provider unavailable"));
        assertEquals("Search Text", search(semantic, "semantic").getQuery());
        SolrQuery hybridQuery = search(hybrid, "hybrid");
        assertFalse(hybridQuery.getBool(SolrHybridSearchPlugin.HYBRID_SEARCH_REQUEST_PARAM, false));
        assertNull(hybridQuery.get(SolrHybridSearchPlugin.HYBRID_SEARCH_JSON_PARAM));
    }

    private void configure(String strategy) {
        when(configuration.getProperty("embeddings.indexing.strategy", "single")).thenReturn(strategy);
        String[] fields = strategy.equals("single") ? new String[] {"dc.title"}
                : new String[] {"dc.title", "dc.subject"};
        when(configuration.getArrayProperty("embeddings.indexing.fields", new String[] {"dc.title"}))
                .thenReturn(fields);
        EmbeddingIndexingConfiguration indexing = new EmbeddingIndexingConfiguration(configuration);
        ReflectionTestUtils.setField(semantic, "indexingConfiguration", indexing);
        ReflectionTestUtils.setField(hybrid, "indexingConfiguration", indexing);
    }

    private void setParser(String parser) {
        when(configuration.getProperty("embeddings.search.query.parser", "knn")).thenReturn(parser);
    }

    private SolrQuery search(SolrServiceSearchPlugin plugin, String type) throws SearchServiceException {
        return search(plugin, type, "Search Text");
    }

    private SolrQuery search(SolrServiceSearchPlugin plugin, String type, String text) throws SearchServiceException {
        DiscoverQuery discoverQuery = new DiscoverQuery();
        discoverQuery.addProperty(VectorConstants.SEARCH_TYPE_PROPERTY, type);
        SolrQuery solrQuery = new SolrQuery(text);
        solrQuery.setRows(10);
        solrQuery.setStart(0);
        solrQuery.addFilterQuery("search.resourcetype:2");
        plugin.additionalSearchParameters(null, discoverQuery, solrQuery);
        return solrQuery;
    }
}
