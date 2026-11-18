# Solr Schema Changes for Multi-Valued Dense Vectors

The repository's Discovery configset for Solr 9.11 supports all three indexing strategies.
`single` and `combined` write one vector to the item document. `multiple` writes an
ordered list of vectors to the same item update, and Solr creates the vector child documents.

## Schema Changes Always Required

### 1. Dense vector field type

```xml
<fieldType name="knn_vector" class="solr.DenseVectorField" vectorDimension="1024" similarityFunction="dot_product" knnAlgorithm="hnsw" />
```

### 2. Single-vector field

```xml
<field name="vector" type="knn_vector" indexed="true" stored="false" />
```

## Additional Schema Requirements for Multiple

These fields support `embeddings.indexing.strategy = multiple`.

### 1. Nested document field type

```xml
<fieldType name="_nest_path_" class="solr.NestPathField" />
```

### 2. Nested-system fields

```xml
<field name="_root_" type="string" indexed="true" stored="false" docValues="false" />
<field name="_nest_path_" type="_nest_path_" indexed="true" stored="true" />
```

### 3. Multi-valued vector field

```xml
<field name="vector_multivalued" type="knn_vector" indexed="true" stored="false" multiValued="true" />
```

### 4. Core DSpace identity fields must not be required

```xml
<field name="search.resourceid" type="string" indexed="true" stored="true" required="false" omitNorms="true" />
<field name="search.resourcetype" type="string" indexed="true" stored="true" required="false" omitNorms="true" />
<field name="search.uniqueid" type="string" indexed="true" stored="true" required="false" omitNorms="true" docValues="true"/>
```

Reason: multi-valued vectors generate child documents that do not carry all top-level required fields.

### 5. `_root_` compatibility with unique key

```xml
<uniqueKey>search.uniqueid</uniqueKey>
```

Because `search.uniqueid` is `type="string"`, `_root_` must also be `type="string"`.

## Query Behavior (Current Implementation)

The vector query can be used directly by semantic search or as the vector component of hybrid search. Hybrid search is executed through the `/combined` handler, which uses Solr's `CombinedQuerySearchHandler` and RRF to combine the lexical and vector rankings.

### Single and combined

Both strategies query `vector` directly with the configured parser.

- `knn` uses `{!knn f=vector topK=N}[...]`.
- `vectorSimilarity` uses `{!vectorSimilarity f=vector minReturn=X}[...]`.

### Multiple

Both parsers query `vector_multivalued` and join the results back to items using
`{!parent which=$allParents score=max v=$children.q}`. The parent mask matches
root documents using `*:* -_nest_path_:*`. KNN passes that mask as `childrenOf` so
the nearest-neighbor limit applies to distinct parent items. With `vectorSimilarity`,
each child vector is subject to the minimum similarity threshold, and the best
matching child score ranks the item.

Solr generates the children from the input vector list. DSpace preserves the
configured field order and the provider's input-to-vector mapping. The generated
children have no metadata field name attached. The number of child documents
and vector index size grow with the number of populated fields.

See the [strategy configuration and reindex instructions](semantic-search-overview.md).
