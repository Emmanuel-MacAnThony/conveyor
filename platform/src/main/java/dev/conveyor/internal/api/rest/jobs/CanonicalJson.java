package dev.conveyor.internal.api.rest.jobs;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

/**
 * Turns JSON into one fixed spelling: no spaces, object keys sorted, at every depth.
 *
 * <p>Why: a repeated idempotency key is only a retry if the payload is the same. Compared
 * as text, {@code {"a":1,"b":2}} and {@code {"b":2, "a":1}} would differ, and an honest
 * retry would get 409 key_reused. One spelling per meaning makes text comparison safe.
 *
 * <p>Array order is kept: {@code [1,2]} and {@code [2,1]} mean different things in JSON.
 */
final class CanonicalJson {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private CanonicalJson() {
    }

    static String of(JsonNode node) {
        return sorted(node).toString();
    }

    private static JsonNode sorted(JsonNode node) {
        if (node.isObject()) {
            ObjectNode copy = NODES.objectNode();
            // ObjectNode keeps insertion order, so inserting in sorted order is enough.
            List<String> names = node.propertyNames().stream().sorted().toList();
            for (String name : names) {
                copy.set(name, sorted(node.get(name)));
            }
            return copy;
        }
        if (node.isArray()) {
            ArrayNode copy = NODES.arrayNode();
            for (JsonNode element : node.values()) {
                copy.add(sorted(element));
            }
            return copy;
        }
        return node;
    }
}
