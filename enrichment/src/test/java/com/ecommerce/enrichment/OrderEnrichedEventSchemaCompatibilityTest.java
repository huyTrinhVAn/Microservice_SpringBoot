package com.ecommerce.enrichment;

import org.apache.avro.JsonProperties;
import org.apache.avro.Schema;
import org.apache.avro.SchemaCompatibility;
import org.apache.avro.SchemaCompatibility.SchemaCompatibilityType;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards the OrderEnrichedEvent contract between enrichment-service (producer) and its consumers.
 *
 * <p>Every released version of the schema is kept in {@code src/test/resources/avro-history}.
 * The current schema must be FULL_TRANSITIVE compatible with all of them:
 * <ul>
 *   <li>BACKWARD: a consumer on the new schema can read events written with any old schema</li>
 *   <li>FORWARD: a consumer still on an old schema can read events written with the new schema</li>
 * </ul>
 * That lets producer and consumers be deployed independently, in any order.
 * When you release a schema change, add a copy of it to avro-history as the next version.
 */
class OrderEnrichedEventSchemaCompatibilityTest {

    private static final Path CURRENT = Path.of("src/main/avro/OrderEnrichedEvent.avsc");
    private static final Path HISTORY = Path.of("src/test/resources/avro-history");

    @TestFactory
    Stream<DynamicTest> currentSchemaIsFullyCompatibleWithEveryReleasedVersion() throws IOException {
        Schema current = parse(CURRENT);
        List<Path> released;
        try (Stream<Path> files = Files.list(HISTORY)) {
            released = files.filter(p -> p.toString().endsWith(".avsc")).sorted().toList();
        }
        assertThat(released).as("at least one released schema version in %s", HISTORY).isNotEmpty();

        return released.stream().map(path -> DynamicTest.dynamicTest(path.getFileName().toString(), () -> {
            Schema old = parse(path);
            assertCompatible(current, old, "BACKWARD (new consumer reads old events)");
            assertCompatible(old, current, "FORWARD (old consumer reads new events)");
        }));
    }

    // --- Examples documenting which changes are safe -------------------------------------------

    @Test
    void addingOptionalFieldWithDefault_isCompatibleBothWays() throws IOException {
        Schema current = parse(CURRENT);
        Schema evolved = withExtraField(current, new Schema.Field("couponCode",
                Schema.createUnion(Schema.create(Schema.Type.NULL), Schema.create(Schema.Type.STRING)),
                "Optional coupon applied to the order", JsonProperties.NULL_VALUE));

        assertThat(compatibility(evolved, current)).isEqualTo(SchemaCompatibilityType.COMPATIBLE);
        assertThat(compatibility(current, evolved)).isEqualTo(SchemaCompatibilityType.COMPATIBLE);
    }

    @Test
    void addingRequiredFieldWithoutDefault_breaksNewConsumersReadingOldEvents() throws IOException {
        Schema current = parse(CURRENT);
        Schema evolved = withExtraField(current, new Schema.Field("currency", Schema.create(Schema.Type.STRING)));

        // New reader expects 'currency' but old events don't have it and there's no default.
        assertThat(compatibility(evolved, current)).isEqualTo(SchemaCompatibilityType.INCOMPATIBLE);
    }

    @Test
    void removingRequiredField_breaksOldConsumersReadingNewEvents() throws IOException {
        Schema current = parse(CURRENT);
        Schema evolved = withoutField(current, "orderId");

        // Old reader still expects 'orderId' (no default) but new events no longer carry it.
        assertThat(compatibility(current, evolved)).isEqualTo(SchemaCompatibilityType.INCOMPATIBLE);
    }

    // --- helpers --------------------------------------------------------------------------------

    private static Schema parse(Path path) throws IOException {
        return new Schema.Parser().parse(Files.readString(path));
    }

    private static SchemaCompatibilityType compatibility(Schema reader, Schema writer) {
        return SchemaCompatibility.checkReaderWriterCompatibility(reader, writer).getType();
    }

    private static void assertCompatible(Schema reader, Schema writer, String direction) {
        var result = SchemaCompatibility.checkReaderWriterCompatibility(reader, writer);
        assertThat(result.getType())
                .as("%s: %s", direction, result.getResult().getIncompatibilities())
                .isEqualTo(SchemaCompatibilityType.COMPATIBLE);
    }

    private static Schema withExtraField(Schema base, Schema.Field extra) {
        List<Schema.Field> fields = copyFields(base);
        fields.add(extra);
        return Schema.createRecord(base.getName(), base.getDoc(), base.getNamespace(), false, fields);
    }

    private static Schema withoutField(Schema base, String name) {
        List<Schema.Field> fields = copyFields(base);
        fields.removeIf(f -> f.name().equals(name));
        return Schema.createRecord(base.getName(), base.getDoc(), base.getNamespace(), false, fields);
    }

    private static List<Schema.Field> copyFields(Schema base) {
        List<Schema.Field> fields = new ArrayList<>();
        for (Schema.Field f : base.getFields()) {
            fields.add(new Schema.Field(f, f.schema()));
        }
        return fields;
    }
}
