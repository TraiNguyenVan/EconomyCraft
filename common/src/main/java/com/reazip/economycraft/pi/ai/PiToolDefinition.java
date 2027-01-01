package com.reazip.economycraft.pi.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * JSON-Schema tool declaration ported from {@code @earendil-works/pi-ai}.
 */
public record PiToolDefinition(
        String name,
        String description,
        JsonObject parametersSchema
) {
    public PiToolDefinition {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Tool name must not be blank");
        }
        description = (description == null) ? "" : description;
        parametersSchema = (parametersSchema == null) ? emptyObjectSchema() : parametersSchema;
    }

    public static JsonObject emptyObjectSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", new JsonObject());
        return schema;
    }

    public static JsonObject objectSchema(JsonObject properties, String... required) {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", properties);
        if (required != null && required.length > 0) {
            JsonArray req = new JsonArray();
            for (String r : required) {
                req.add(r);
            }
            schema.add("required", req);
        }
        return schema;
    }

    public static JsonObject prop(String type, String description) {
        JsonObject p = new JsonObject();
        p.addProperty("type", type);
        p.addProperty("description", description);
        return p;
    }
}
