/**
 * The contents of this file are subject to the license and copyright
 * detailed in the LICENSE and NOTICE files at the root of the source
 * tree and available online at
 *
 * http://www.dspace.org/license/
 */
package org.dspace.discovery;

import java.io.IOException;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.solr.common.SolrInputDocument;
import org.dspace.content.Item;
import org.dspace.content.service.ItemService;
import org.dspace.core.Context;
import org.dspace.discovery.embedding.EmbeddingService;
import org.dspace.discovery.indexobject.IndexableItem;
import org.dspace.services.ConfigurationService;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Adds dense-vector embeddings to Solr documents during discovery indexing.
 */
public class SolrVectorIndexPlugin implements SolrServiceIndexPlugin {

    private static final Logger log = LogManager.getLogger(SolrVectorIndexPlugin.class);

    @Autowired
    private ItemService itemService;

    @Autowired
    private ConfigurationService configurationService;

    @Autowired
    private EmbeddingService embeddingService;

    @Autowired
    private EmbeddingIndexingConfiguration indexingConfiguration;

    @Override
    @SuppressWarnings("rawtypes")
    public void additionalIndex(Context context, IndexableObject indexableObject, SolrInputDocument document) {
        if (!(indexableObject instanceof IndexableItem indexableItem)
                || (!configurationService.getBooleanProperty(VectorConstants.SEMANTIC_SEARCH_ENABLED_PROPERTY, false)
                && !configurationService.getBooleanProperty(VectorConstants.HYBRID_SEARCH_ENABLED_PROPERTY, false))) {
            return;
        }

        Item item = indexableItem.getIndexedObject();
        List<String> inputs = indexingConfiguration.prepareInputs(itemService, item);
        if (inputs.isEmpty()) {
            return;
        }

        String apiUrl = configurationService.getProperty(VectorConstants.API_URL_INDEXING_PROPERTY);
        String model = configurationService.getProperty(VectorConstants.MODEL_PROPERTY);
        String apiKey = configurationService.getProperty(VectorConstants.API_KEY_INDEXING_PROPERTY);
        try {
            List<List<Float>> vectors = embeddingService.embed(inputs, apiUrl, model, apiKey);
            if (vectors.size() != inputs.size()) {
                log.error("Expected {} embeddings for item {}, received {}", inputs.size(), item.getID(),
                        vectors.size());
                return;
            }
            if (indexingConfiguration.usesMultipleVectors()) {
                document.setField(indexingConfiguration.vectorField(), vectors);
            } else {
                document.setField(indexingConfiguration.vectorField(), vectors.get(0));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Embedding request interrupted for item {}", item.getID());
        } catch (IOException | RuntimeException e) {
            // Keep lexical indexing available if embedding generation fails.
            log.error("Could not generate embeddings for item {} (input character counts: {})",
                    item.getID(), inputs.stream().map(String::length).toList(), e);
        }
    }
}
