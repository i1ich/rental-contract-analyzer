package com.leaselens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leaselens.service.LicenseGate;
import com.leaselens.service.LicenseStore;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Runs the license rules against {@code spec/vectors/*.jsonl}, which an independent oracle writes
 * from the statements (see {@code spec/README.md}). A failure here means the code and the spec
 * disagree: find out which one is wrong before changing either.
 */
class SpecVectorsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String KEY = "LL-AAAA-BBBB";

    @TestFactory
    Stream<DynamicTest> licenseExpiry() throws IOException {
        return vectors("license_expiry").map(v -> DynamicTest.dynamicTest(v.get("in").toString(), () ->
                assertEquals(v.get("out").asText(),
                        LicenseStore.nextExpiry(Instant.parse(v.at("/in/createdAt").asText())).toString())));
    }

    @TestFactory
    Stream<DynamicTest> licenseState() throws IOException {
        return vectors("license_state").map(v -> DynamicTest.dynamicTest(v.get("in").toString(), () -> {
            JsonNode in = v.get("in");
            Instant now = Instant.parse(in.get("now").asText());
            FakeDynamoDbClient db = new FakeDynamoDbClient();
            LicenseStore store = new LicenseStore(db, "leaselens-analyses-test");
            store.create(KEY, in.get("remainingUses").asInt(), "friend", null,
                    in.get("expiresAt").isNull() ? null : Instant.parse(in.get("expiresAt").asText()));
            db.setAttributeForTest("license#" + KEY, "status", in.get("status").isNull()
                    ? null : AttributeValue.builder().s(in.get("status").asText()).build());

            String expected = v.at("/out/state").asText();
            LicenseStore.License license = store.find(KEY);
            assertEquals(expected, license.state(now).name().toLowerCase(java.util.Locale.ROOT));
            assertEquals(v.at("/out/chargeable").asBoolean(), license.isChargeable());
            LicenseGate.Rejection rejection = LicenseGate.check(store, KEY, now);
            assertEquals(expected, rejection == null ? "active" : rejection.reason());
        }));
    }

    private static Stream<JsonNode> vectors(String name) throws IOException {
        List<String> lines = Files.readAllLines(Path.of("../../spec/vectors", name + ".jsonl"));
        assertFalse(lines.isEmpty(), "no vectors in " + name);
        return lines.stream().map(line -> {
            try {
                return MAPPER.readTree(line);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
    }
}
