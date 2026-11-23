# Semantic and hybrid Discovery search

Semantic search ranks items by the similarity between query and item embeddings.
Hybrid search combines the lexical and vector rankings with Reciprocal Rank Fusion
(RRF) through the Solr 9.11 `/combined` handler. Discovery REST accepts
`searchType=lexical|semantic|hybrid`.

## Indexing strategies

Set `embeddings.indexing.strategy` and `embeddings.indexing.fields` in
`dspace/config/modules/embeddings.cfg` or override them in `local.cfg`.

| Strategy | Input per item | Solr field |
| --- | --- | --- |
| `single` | One configured metadata field | `vector` |
| `combined` | Two or more fields formatted as one input | `vector` |
| `multiple` | One input for each populated configured field | `vector_multivalued` |

Use exact metadata field names in `schema.element[.qualifier]` form, with each
field listed once. DSpace joins repeated values within a field with a space in
DSpace metadata order and skips blank values. If every field is empty, the item
is indexed without a vector. All strategies submit complete prepared input to the
provider, regardless of length.

### Single

```properties
embeddings.indexing.strategy = single
embeddings.indexing.fields = dc.title
```

### Combined with concatenation

```properties
embeddings.indexing.strategy = combined
embeddings.indexing.fields = dc.title, dc.description.abstract
embeddings.indexing.combined.format = concat
embeddings.indexing.combined.separator = " | "
```

DSpace joins the populated fields in configured order. Double quotes preserve
spaces around the separator. Escape literal commas in separators or templates
as `\,` because the DSpace configuration parser treats commas as list delimiters.

### Combined with a template

```properties
embeddings.indexing.strategy = combined
embeddings.indexing.fields = dc.title, dc.description.abstract
embeddings.indexing.combined.format = template
embeddings.indexing.combined.template = title: {dc.title} | text: {dc.description.abstract}
```

The template specifies the placement and order of its placeholders. It must
reference every configured field and may reference only those fields. If any
field is missing, DSpace concatenates the available fields in configured order
with the configured separator, without template labels.

### Multiple

```properties
embeddings.indexing.strategy = multiple
embeddings.indexing.fields = dc.title, dc.description.abstract, dc.subject
```

A populated field produces its own vector even when another field contains
identical text. Solr returns each matching item once, ranked by its best matching
child vector. See the [Solr schema and query details](Solr%20Schema%20Changes%20for%20Multi-Valued%20Dense%20Vectors.md).

## Provider and search settings

Semantic and hybrid search are independently disabled by default. Enable
`semantic.search.enabled`, `hybrid.search.enabled`, or both to generate vectors
during indexing. Use the same embedding model and output dimensions at both
endpoints. The bundled Solr schema expects 768-dimensional unit-length
vectors for dot-product similarity. Configure the provider to reject input
that exceeds its model context limit. An endpoint that silently truncates input,
such as Ollama's standard OpenAI-compatible embeddings endpoint, can return a
successful response for incomplete text. DSpace can report length errors when
the provider rejects the request.

If the provider rejects an item's batch, DSpace logs the failure and indexes
the item for lexical search. Query-time provider failures fall back to lexical
search. Both semantic and hybrid search support `knn` and `vectorSimilarity`.
Both modes use `embeddings.search.min.return` as the `vectorSimilarity` threshold.
The parser, topK settings, and RRF constant are set in `embeddings.cfg`.

### Query template

To apply the EmbeddingGemma 2 search prompt, add this setting to `local.cfg`.

```properties
embeddings.search.query.template = task: search result | query: {query}
```

DSpace replaces `{query}` with the normalized search text before sending it to
the embedding provider. In hybrid search, the lexical part still uses the
original Solr query. Highlighting uses the normalized search text. Leave the
setting empty to send the normalized query as-is. A nonempty template without
`{query}` triggers the lexical fallback. Escape literal commas as `\\,`.
See the [EmbeddingGemma 2 task prompts](https://gemma.ai/models/embeddinggemma/inference/#optimizing-embeddings-with-task-prompts).

Changing only the query template requires no Discovery reindex or schema change.
To roll back the query template, remove the override or set it to an empty value.

## Upgrade, reindex, and rollback

For an existing deployment with a single metadata source, select `single` and
set its field. For an existing deployment with separate vectors, select
`multiple` and list the former primary field followed by the other fields.
Remove the superseded settings from local overrides.

Restart indexing and search processes with the same strategy settings. Rebuild
the **entire Discovery index** for the upgrade and whenever the strategy, fields,
combined formatting, model, or dimensions change. Apply a matching Solr
configset before rebuilding if the schema also changes. During the rebuild,
vector and lexical results may be incomplete. For deployments that cannot
tolerate this, build a separate core and switch indexing and search together.

```bash
[dspace]/bin/dspace index-discovery -b
```

A full rebuild clears vectors from the previous configuration. Normal item
updates replace that item's document and any vector children. To roll back,
restore the previous application, strategy configuration, and matching Solr
configset, and either restore the matching index snapshot or rebuild Discovery
with the restored settings.
