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
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

import org.apache.solr.common.SolrInputDocument;
import org.dspace.content.Item;
import org.dspace.content.MetadataValue;
import org.dspace.content.service.ItemService;
import org.dspace.discovery.embedding.EmbeddingService;
import org.dspace.discovery.indexobject.IndexableItem;
import org.dspace.servicemanager.config.DSpaceConfigurationService;
import org.dspace.services.ConfigurationService;
import org.junit.Before;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Tests model input preparation and the resulting Solr fields.
 */
public class SolrVectorIndexPluginTest {

    private static final String TITLE = "dc.title";
    private static final String ABSTRACT = "dc.description.abstract";
    private static final String SUBJECT = "dc.subject";
    private static final String LONG_TEXT = "Long input with $ and \\ and {braces}.\n".repeat(2000);
    private static final String URL = "https://example.com/embeddings";
    private static final String MODEL = "test-model";
    private static final List<Float> FIRST_VECTOR = List.of(1.0f, 0.0f);
    private static final List<Float> SECOND_VECTOR = List.of(0.0f, 1.0f);

    private final ConfigurationService configuration = mock(ConfigurationService.class);
    private final ItemService itemService = mock(ItemService.class);
    private final EmbeddingService embeddings = mock(EmbeddingService.class);
    private final IndexableItem indexed = mock(IndexableItem.class);
    private final Item item = mock(Item.class);
    private final SolrVectorIndexPlugin plugin = new SolrVectorIndexPlugin();

    @Before
    public void setUp() {
        when(configuration.getBooleanProperty(VectorConstants.SEMANTIC_SEARCH_ENABLED_PROPERTY, false))
                .thenReturn(true);
        when(configuration.getProperty(VectorConstants.API_URL_INDEXING_PROPERTY)).thenReturn(URL);
        when(configuration.getProperty(VectorConstants.MODEL_PROPERTY)).thenReturn(MODEL);
        when(indexed.getIndexedObject()).thenReturn(item);
        ReflectionTestUtils.setField(plugin, "configurationService", configuration);
        ReflectionTestUtils.setField(plugin, "itemService", itemService);
        ReflectionTestUtils.setField(plugin, "embeddingService", embeddings);
    }

    @Test
    public void singleEmbedsCompleteFieldIncludingRepeatedValues() throws Exception {
        configure("single", TITLE);
        metadata(TITLE, "", LONG_TEXT, null, "  ", "Second value");
        String expected = LONG_TEXT + " Second value";
        when(embeddings.embed(List.of(expected), URL, MODEL, null)).thenReturn(List.of(FIRST_VECTOR));

        SolrInputDocument document = index();
        assertEquals(FIRST_VECTOR, document.getFieldValues(VectorConstants.VECTOR_FIELD));
        assertFalse(document.containsKey(VectorConstants.VECTOR_MULTIVALUED_FIELD));
    }

    @Test
    public void combinedConcatenatesCompleteFieldsInConfiguredOrder() throws Exception {
        configure("combined", SUBJECT, ABSTRACT, TITLE);
        when(configuration.getProperty("embeddings.indexing.combined.separator", " | ")).thenReturn("\" :: \"");
        metadata(TITLE, "Title");
        metadata(SUBJECT, "One", "Two");
        metadata(ABSTRACT, LONG_TEXT);
        String expected = "One Two :: " + LONG_TEXT + " :: Title";
        when(embeddings.embed(List.of(expected), URL, MODEL, null)).thenReturn(List.of(FIRST_VECTOR));

        assertEquals(FIRST_VECTOR, index().getFieldValues(VectorConstants.VECTOR_FIELD));
    }

    @Test
    public void combinedTemplateRendersCompleteValuesAndFallsBackForMissingMetadata() throws Exception {
        configure("combined", TITLE, ABSTRACT);
        template("title: {dc.title} | text: {dc.description.abstract}");
        metadata(TITLE, "Title");
        metadata(ABSTRACT, LONG_TEXT);
        when(embeddings.embed(List.of("title: Title | text: " + LONG_TEXT), URL, MODEL, null))
                .thenReturn(List.of(FIRST_VECTOR));

        assertEquals(FIRST_VECTOR, index().getFieldValues(VectorConstants.VECTOR_FIELD));

        when(itemService.getMetadataByMetadataString(item, TITLE)).thenReturn(null);
        when(embeddings.embed(List.of(LONG_TEXT), URL, MODEL, null)).thenReturn(List.of(SECOND_VECTOR));

        assertEquals(SECOND_VECTOR, index().getFieldValues(VectorConstants.VECTOR_FIELD));
    }

    @Test
    public void multipleEmbedsEachPopulatedFieldInOrderEvenWithEqualText() throws Exception {
        configure("multiple", ABSTRACT, TITLE, SUBJECT, "dc.publisher");
        metadata(ABSTRACT, LONG_TEXT);
        metadata(TITLE, null, "");
        metadata(SUBJECT, "One", "Two");
        metadata("dc.publisher", "One Two");
        List<List<Float>> vectors = List.of(FIRST_VECTOR, SECOND_VECTOR, SECOND_VECTOR);
        when(embeddings.embed(List.of(LONG_TEXT, "One Two", "One Two"), URL, MODEL, null)).thenReturn(vectors);

        SolrInputDocument document = index();
        assertEquals(vectors, document.getFieldValues(VectorConstants.VECTOR_MULTIVALUED_FIELD));
        assertFalse(document.containsKey(VectorConstants.VECTOR_FIELD));
    }

    @Test
    public void emptyMetadataDoesNotCallProvider() {
        configure("combined", TITLE, ABSTRACT);
        template("title: {dc.title} | text: {dc.description.abstract}");
        metadata(TITLE, "  ", null);
        when(itemService.getMetadataByMetadataString(item, ABSTRACT)).thenReturn(null);

        assertEquals(1, index().size());
        verifyNoInteractions(embeddings);
    }

    @Test
    public void strategyAndMetadataChangesRebuildTheItemDocument() throws Exception {
        metadata(TITLE, "Title");
        metadata(SUBJECT, "One", "Two");
        when(embeddings.embed(List.of("Title", "One Two"), URL, MODEL, null))
                .thenReturn(List.of(FIRST_VECTOR, SECOND_VECTOR));
        when(embeddings.embed(List.of("Title"), URL, MODEL, null)).thenReturn(List.of(FIRST_VECTOR));

        configure("multiple", TITLE, SUBJECT);
        assertEquals(List.of(FIRST_VECTOR, SECOND_VECTOR),
                index().getFieldValues(VectorConstants.VECTOR_MULTIVALUED_FIELD));

        metadata(SUBJECT, "");
        assertEquals(List.of(FIRST_VECTOR), index().getFieldValues(VectorConstants.VECTOR_MULTIVALUED_FIELD));

        configure("single", TITLE);
        SolrInputDocument rebuilt = index();
        assertEquals(FIRST_VECTOR, rebuilt.getFieldValues(VectorConstants.VECTOR_FIELD));
        assertFalse(rebuilt.containsKey(VectorConstants.VECTOR_MULTIVALUED_FIELD));
    }

    @Test
    public void providerFailureOrIncompleteBatchLeavesLexicalDocument() throws Exception {
        configure("multiple", TITLE, ABSTRACT);
        metadata(TITLE, "Title");
        metadata(ABSTRACT, LONG_TEXT);
        when(embeddings.embed(List.of("Title", LONG_TEXT), URL, MODEL, null))
                .thenThrow(new IOException("Provider rejected the complete input due to its context limit"))
                .thenReturn(List.of(FIRST_VECTOR));

        assertEquals(1, index().size());
        assertEquals(1, index().size());
    }

    @Test
    public void validatesStrategyAndFieldList() {
        assertInvalid("embeddings.indexing.strategy", "unknown", TITLE);
        assertInvalid("embeddings.indexing.fields", "single", TITLE, SUBJECT);
        assertInvalid("embeddings.indexing.fields", "combined", TITLE);
        assertInvalid("embeddings.indexing.fields", "multiple");
        assertInvalid("embeddings.indexing.fields", "multiple", "");
        assertInvalid("embeddings.indexing.fields", "multiple", TITLE, TITLE);
        assertInvalid("embeddings.indexing.fields", "multiple", "dc.title.*");
    }

    @Test
    public void readsOrderedFieldsAndQuotedSeparatorsFromDSpaceConfiguration() {
        DSpaceConfigurationService settings = new DSpaceConfigurationService();
        settings.loadConfig("embeddings.indexing.strategy", "combined");
        settings.loadConfig("embeddings.indexing.fields", SUBJECT + ", " + TITLE);
        settings.loadConfig("embeddings.indexing.combined.format", "concat");
        settings.loadConfig("embeddings.indexing.combined.separator", "\" | \"");
        metadata(TITLE, "Title");
        metadata(SUBJECT, "Subject");

        assertEquals(List.of("Subject | Title"),
                new EmbeddingIndexingConfiguration(settings).prepareInputs(itemService, item));
    }

    @Test
    public void validatesOnlyActiveCombinedSettings() {
        configure("combined", TITLE, ABSTRACT);
        when(configuration.getProperty("embeddings.indexing.combined.format", "concat")).thenReturn("invalid");
        assertConfigurationError("embeddings.indexing.combined.format");
        for (String value : Arrays.asList(null, "", "constant", "{dc.title}", "{dc.title} {dc.subject}",
                "{dc.title} {{dc.description.abstract}}")) {
            template(value);
            assertConfigurationError("embeddings.indexing.combined.template");
        }

        configure("single", TITLE);
        template("invalid");
        assertEquals(VectorConstants.VECTOR_FIELD, indexSettings().vectorField());
        configure("multiple", TITLE);
        template("invalid");
        assertEquals(VectorConstants.VECTOR_MULTIVALUED_FIELD, indexSettings().vectorField());
    }

    private void assertInvalid(String property, String strategy, String... fields) {
        configure(strategy, fields);
        assertConfigurationError(property);
    }

    private void assertConfigurationError(String property) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, this::indexSettings);
        assertTrue(error.getMessage(), error.getMessage().contains(property));
    }

    private void configure(String strategy, String... fields) {
        when(configuration.getProperty("embeddings.indexing.strategy", "single")).thenReturn(strategy);
        when(configuration.getArrayProperty("embeddings.indexing.fields", new String[] {TITLE})).thenReturn(fields);
        when(configuration.getProperty("embeddings.indexing.combined.format", "concat")).thenReturn("concat");
        when(configuration.getProperty("embeddings.indexing.combined.separator", " | ")).thenReturn(" | ");
    }

    private void template(String value) {
        when(configuration.getProperty("embeddings.indexing.combined.format", "concat")).thenReturn("template");
        when(configuration.getProperty("embeddings.indexing.combined.template")).thenReturn(value);
    }

    private EmbeddingIndexingConfiguration indexSettings() {
        return new EmbeddingIndexingConfiguration(configuration);
    }

    private void metadata(String field, String... texts) {
        List<MetadataValue> values = Arrays.stream(texts).map(text -> {
            MetadataValue value = mock(MetadataValue.class);
            when(value.getValue()).thenReturn(text);
            return value;
        }).toList();
        when(itemService.getMetadataByMetadataString(item, field)).thenReturn(values);
    }

    private SolrInputDocument index() {
        ReflectionTestUtils.setField(plugin, "indexingConfiguration", indexSettings());
        SolrInputDocument document = new SolrInputDocument();
        document.setField("search.uniqueid", "item");
        plugin.additionalIndex(null, indexed, document);
        return document;
    }
}
