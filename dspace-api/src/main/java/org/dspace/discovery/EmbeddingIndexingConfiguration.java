/**
 * The contents of this file are subject to the license and copyright
 * detailed in the LICENSE and NOTICE files at the root of the source
 * tree and available online at
 *
 * http://www.dspace.org/license/
 */
package org.dspace.discovery;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.dspace.content.Item;
import org.dspace.content.MetadataValue;
import org.dspace.content.service.ItemService;
import org.dspace.services.ConfigurationService;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Validates embedding indexing settings and prepares the complete model inputs.
 */
public class EmbeddingIndexingConfiguration {

    private static final String STRATEGY = "embeddings.indexing.strategy";
    private static final String FIELDS = "embeddings.indexing.fields";
    private static final String FORMAT = "embeddings.indexing.combined.format";
    private static final String SEPARATOR = "embeddings.indexing.combined.separator";
    private static final String TEMPLATE = "embeddings.indexing.combined.template";
    private static final Pattern METADATA_FIELD = Pattern.compile("[^.\\s{},*]+(?:\\.[^.\\s{},*]+){1,2}");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([^{}]*)}");

    private enum Strategy {
        SINGLE, COMBINED, MULTIPLE
    }

    private final Strategy strategy;
    private final List<String> fields;
    private final String separator;
    private final String template;

    @Autowired
    public EmbeddingIndexingConfiguration(ConfigurationService configurationService) {
        String configuredStrategy = configurationService.getProperty(STRATEGY, "single");
        try {
            strategy = Strategy.valueOf(configuredStrategy.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(STRATEGY + " must be single, combined or multiple", e);
        }

        fields = List.of(configurationService.getArrayProperty(FIELDS, new String[] {"dc.title"}))
                     .stream().map(String::strip).toList();
        if (fields.stream().anyMatch(field -> !METADATA_FIELD.matcher(field).matches())
                || new HashSet<>(fields).size() != fields.size()) {
            throw new IllegalArgumentException(FIELDS + " must contain distinct metadata fields in "
                    + "schema.element[.qualifier] form");
        }
        boolean validFieldCount = switch (strategy) {
            case SINGLE -> fields.size() == 1;
            case COMBINED -> fields.size() >= 2;
            case MULTIPLE -> !fields.isEmpty();
        };
        if (!validFieldCount) {
            throw new IllegalArgumentException(FIELDS + " requires exactly one field for single, at least two for "
                    + "combined, or at least one for multiple");
        }

        if (strategy == Strategy.COMBINED) {
            String format = configurationService.getProperty(FORMAT, "concat").strip();
            template = switch (format.toLowerCase(Locale.ROOT)) {
                case "concat" -> null;
                case "template" -> validateTemplate(configurationService.getProperty(TEMPLATE));
                default -> throw new IllegalArgumentException(FORMAT + " must be concat or template");
            };
            String configuredSeparator = configurationService.getProperty(SEPARATOR, " | ");
            // Quotes preserve leading and trailing spaces through the properties parser.
            separator = StringUtils.unwrap(configuredSeparator, '"');
        } else {
            template = null;
            separator = null;
        }
    }

    private String validateTemplate(String value) {
        if (StringUtils.isBlank(value)) {
            throw new IllegalArgumentException(TEMPLATE + " is required for template format");
        }
        var placeholders = PLACEHOLDER.matcher(value);
        Set<String> referencedFields = new HashSet<>();
        while (placeholders.find()) {
            String field = placeholders.group(1);
            if (!fields.contains(field)) {
                throw new IllegalArgumentException(TEMPLATE + " references an unconfigured metadata field: " + field);
            }
            referencedFields.add(field);
        }
        String literalText = placeholders.reset().replaceAll("");
        if (!referencedFields.containsAll(fields) || literalText.indexOf('{') >= 0 || literalText.indexOf('}') >= 0) {
            throw new IllegalArgumentException(TEMPLATE + " must contain a valid placeholder for each field in "
                    + FIELDS);
        }
        return value;
    }

    boolean usesMultipleVectors() {
        return strategy == Strategy.MULTIPLE;
    }

    String vectorField() {
        return usesMultipleVectors() ? VectorConstants.VECTOR_MULTIVALUED_FIELD : VectorConstants.VECTOR_FIELD;
    }

    List<String> prepareInputs(ItemService itemService, Item item) {
        List<String> fieldTexts = new ArrayList<>();
        for (String field : fields) {
            List<MetadataValue> values = itemService.getMetadataByMetadataString(item, field);
            String text = values == null ? "" : values.stream()
                    .filter(Objects::nonNull)
                    .map(MetadataValue::getValue)
                    .filter(StringUtils::isNotBlank)
                    .collect(Collectors.joining(" "));
            fieldTexts.add(text);
        }

        List<String> availableTexts = fieldTexts.stream().filter(StringUtils::isNotBlank).toList();
        if (strategy != Strategy.COMBINED || availableTexts.isEmpty()) {
            return availableTexts;
        }
        if (template != null && availableTexts.size() == fields.size()) {
            String formatted = PLACEHOLDER.matcher(template).replaceAll(match ->
                    Matcher.quoteReplacement(fieldTexts.get(fields.indexOf(match.group(1)))));
            return List.of(formatted);
        }
        return List.of(String.join(separator, availableTexts));
    }
}
