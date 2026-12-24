package dev.aikido.agent.wrappers.mongo;

import com.mongodb.internal.operation.CountDocumentsOperation;
import com.mongodb.internal.operation.FindOperation;
import dev.aikido.agent_api.collectors.NoSQLCollector;
import dev.aikido.agent_api.vulnerabilities.nosql_injection.NoSQLInjectionDetector;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import org.bson.BsonDocument;
import org.bson.BsonValue;

// Loaded alongside the driver so these types also resolve in an application classloader.
public final class MongoReadAdapter {
    private static final Object UNSUPPORTED_VALUE = new Object();

    private MongoReadAdapter() {}

    public static void scan(Object operation) {
        // Both operations already hold the filter built with the collection's codec registry.
        if (operation instanceof FindOperation<?> find) {
            NoSQLCollector.report("MongoCollection.find", () -> new MongoReadAdapter().normalize(find.getFilter()));
        } else if (operation instanceof CountDocumentsOperation count) {
            NoSQLCollector.report(
                    "MongoCollection.countDocuments", () -> new MongoReadAdapter().normalize(count.getFilter()));
        }
    }

    private Map<String, ?> normalize(BsonDocument filter) {
        return filter == null ? Map.of() : normalizeDocument(filter, 0);
    }

    private Map<String, Object> normalizeDocument(BsonDocument document, int depth) {
        var result = new LinkedHashMap<String, Object>();
        for (var entry : document.entrySet()) {
            result.put(entry.getKey(), normalizeValue(entry.getValue(), depth + 1));
        }
        return result;
    }

    private Object normalizeValue(BsonValue value, int depth) {
        if (depth >= NoSQLInjectionDetector.MAX_DEPTH) {
            return UNSUPPORTED_VALUE;
        }
        // Switching on the name avoids a generated enum switch class in the optional adapter.
        return switch (value.getBsonType().name()) {
            case "DOCUMENT" -> normalizeDocument(value.asDocument(), depth);
            case "ARRAY" -> {
                var elements = new ArrayList<>();
                for (var element : value.asArray()) {
                    elements.add(normalizeValue(element, depth + 1));
                }
                yield elements;
            }
            case "STRING" -> value.asString().getValue();
            case "BOOLEAN" -> value.asBoolean().getValue();
            case "INT32" -> value.asInt32().getValue();
            case "INT64" -> value.asInt64().getValue();
            case "DOUBLE" -> {
                double number = value.asDouble().getValue();
                yield Double.isFinite(number) ? number : UNSUPPORTED_VALUE;
            }
            case "DECIMAL128" -> normalizeDecimal(value);
            case "NULL" -> null;
            default -> UNSUPPORTED_VALUE;
        };
    }

    private static Object normalizeDecimal(BsonValue value) {
        var decimal = value.asDecimal128().getValue();
        if (!decimal.isFinite()) {
            return UNSUPPORTED_VALUE;
        }
        try {
            return decimal.bigDecimalValue();
        } catch (ArithmeticException negativeZero) {
            // BigDecimal cannot represent Decimal128's signed zero.
            return UNSUPPORTED_VALUE;
        }
    }
}
