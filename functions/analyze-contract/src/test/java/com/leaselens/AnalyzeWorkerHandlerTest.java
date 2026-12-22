package com.leaselens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leaselens.service.AnalysisJobStore;
import com.leaselens.service.LicenseStore;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises the background analysis pipeline (extract-text seam, guards, cache, job bookkeeping)
 * using fakes for every AWS-touching dependency, so it runs fully offline.
 *
 * <p>These assertions largely moved here from {@code AnalyzeContractHandlerTest} when analysis
 * became asynchronous — the pipeline is the same, but its outcome is now written to a job record
 * rather than returned as an HTTP response, so what used to be a status-code assertion is now an
 * assertion about the stored job.
 *
 * <p>The fixtures are fictional test data (see the disclaimer header in each fixture file) — not
 * real contracts and not the T2/T7 golden set.
 */
class AnalyzeWorkerHandlerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TABLE = "leaselens-analyses-test";
    private static String fixture01;
    private static String fixture02;

    @BeforeAll
    static void loadFixtures() throws IOException {
        fixture01 = readFixture("fixture-01-deposito-abusivo.txt");
        fixture02 = readFixture("fixture-02-renovacion-automatica.txt");
    }

    private static String readFixture(String name) throws IOException {
        Path path = Path.of("src/test/resources/golden-set-mock", name);
        return Files.readString(path);
    }

    @Test
    void storesAnalysisWithVerbatimQuotes_fixture01() throws Exception {
        assertWorkerProducesValidAnalysis("contracts/fixture-01.pdf", fixture01);
    }

    @Test
    void storesAnalysisWithVerbatimQuotes_fixture02() throws Exception {
        assertWorkerProducesValidAnalysis("contracts/fixture-02.pdf", fixture02);
    }

    private void assertWorkerProducesValidAnalysis(String objectKey, String fixtureText) throws Exception {
        FakeDynamoDbClient db = new FakeDynamoDbClient();
        new AnalysisJobStore(db, TABLE).createPending("job-1");
        AnalyzeWorkerHandler worker = new AnalyzeWorkerHandler(
                new FakeExtractTextInvoker(Map.of(objectKey, fixtureText)),
                db,
                new MockContractAnalysisService());

        worker.handleRequest(Map.of("jobId", "job-1", "objectKey", objectKey), null);

        AnalysisJobStore.Job job = new AnalysisJobStore(db, TABLE).get("job-1");
        assertNotNull(job, "worker must record the job outcome");
        assertEquals(AnalysisJobStore.Status.DONE, job.status());

        JsonNode result = MAPPER.readTree(job.resultJson());
        assertTrue(result.has("summary"));
        assertTrue(result.get("findings").isArray());
        assertFalse(result.get("findings").isEmpty(), "findings should be non-empty");

        for (JsonNode finding : result.get("findings")) {
            String clauseQuote = finding.get("clauseQuote").asText();
            assertTrue(fixtureText.contains(clauseQuote),
                    "clauseQuote must be a verbatim substring of the fixture text: " + clauseQuote);
        }
    }

    @Test
    void cacheHitOnSecondRunSkipsAnalysisServiceAndPopulatesCachedAt() throws Exception {
        String objectKey = "contracts/fixture-01.pdf";
        FakeDynamoDbClient sharedCache = new FakeDynamoDbClient();

        new AnalysisJobStore(sharedCache, TABLE).createPending("job-1");
        new AnalyzeWorkerHandler(
                new FakeExtractTextInvoker(Map.of(objectKey, fixture01)),
                sharedCache,
                new MockContractAnalysisService())
                .handleRequest(Map.of("jobId", "job-1", "objectKey", objectKey), null);

        AnalysisJobStore store = new AnalysisJobStore(sharedCache, TABLE);
        assertTrue(MAPPER.readTree(store.get("job-1").resultJson()).get("cachedAt").isNull());

        // Second run, fresh handler instance sharing the same table — should be served from cache.
        new AnalysisJobStore(sharedCache, TABLE).createPending("job-2");
        new AnalyzeWorkerHandler(
                new FakeExtractTextInvoker(Map.of(objectKey, fixture01)),
                sharedCache,
                new MockContractAnalysisService())
                .handleRequest(Map.of("jobId", "job-2", "objectKey", objectKey), null);

        assertFalse(MAPPER.readTree(store.get("job-2").resultJson()).get("cachedAt").isNull(),
                "second run should be served from cache");
    }

    @Test
    void recordsA422WhenNoTextLayer() {
        FakeDynamoDbClient db = new FakeDynamoDbClient();
        new AnalysisJobStore(db, TABLE).createPending("job-1");
        new AnalyzeWorkerHandler(
                new FakeExtractTextInvoker(Map.of(), false),
                db,
                new MockContractAnalysisService())
                .handleRequest(Map.of("jobId", "job-1", "objectKey", "contracts/scanned.pdf"), null);

        assertFailedWith(db, 422);
    }

    @Test
    void recordsA422WhenTextTooShort() {
        String objectKey = "contracts/tiny.pdf";
        FakeDynamoDbClient db = new FakeDynamoDbClient();
        new AnalysisJobStore(db, TABLE).createPending("job-1");
        new AnalyzeWorkerHandler(
                new FakeExtractTextInvoker(Map.of(objectKey, "muy corto")),
                db,
                new MockContractAnalysisService())
                .handleRequest(Map.of("jobId", "job-1", "objectKey", objectKey), null);

        assertFailedWith(db, 422);
    }

    @Test
    void recordsA400WhenObjectKeyMissing() {
        FakeDynamoDbClient db = new FakeDynamoDbClient();
        new AnalysisJobStore(db, TABLE).createPending("job-1");
        new AnalyzeWorkerHandler(
                new FakeExtractTextInvoker(Map.of()),
                db,
                new MockContractAnalysisService())
                .handleRequest(Map.of("jobId", "job-1"), null);

        assertFailedWith(db, 400);
    }

    /**
     * The failure path matters more here than it did synchronously: nothing is listening to an
     * EVENT invocation's return value, so a failure the worker doesn't write down leaves the
     * client polling PENDING until the job's TTL expires.
     */
    @Test
    void recordsAFailureWhenTheAnalysisServiceThrows() {
        String objectKey = "contracts/fixture-01.pdf";
        FakeDynamoDbClient db = new FakeDynamoDbClient();
        new AnalysisJobStore(db, TABLE).createPending("job-1");
        new AnalyzeWorkerHandler(
                new FakeExtractTextInvoker(Map.of(objectKey, fixture01)),
                db,
                contractText -> {
                    throw new RuntimeException("upstream exploded");
                })
                .handleRequest(Map.of("jobId", "job-1", "objectKey", objectKey), null);

        AnalysisJobStore.Job job = new AnalysisJobStore(db, TABLE).get("job-1");
        assertNotNull(job, "a crash must still leave a terminal job record behind");
        assertEquals(AnalysisJobStore.Status.FAILED, job.status());
        assertEquals(500, job.errorStatusCode());
        // The user-facing message must not carry the internal failure detail.
        assertFalse(job.errorMessage().contains("upstream exploded"));
        assertNull(job.resultJson());
    }

    // ---- T18: a license use is spent only by a successful analysis ---------------------------

    @Test
    void successfulAnalysisSpendsOneUseAndRecordsTheBalance() {
        String objectKey = "contracts/fixture-01.pdf";
        FakeDynamoDbClient db = new FakeDynamoDbClient();
        LicenseStore licenses = new LicenseStore(db, TABLE);
        licenses.create("LL-AAAA-BBBB", 300, "friend");

        new AnalysisJobStore(db, TABLE).createPending("job-1");
        new AnalyzeWorkerHandler(
                new FakeExtractTextInvoker(Map.of(objectKey, fixture01)), db, new MockContractAnalysisService())
                .handleRequest(Map.of("jobId", "job-1", "objectKey", objectKey, "licenseKey", "LL-AAAA-BBBB"), null);

        assertEquals(299, licenses.find("LL-AAAA-BBBB").remainingUses());
        AnalysisJobStore.Job job = new AnalysisJobStore(db, TABLE).get("job-1");
        assertEquals(AnalysisJobStore.Status.DONE, job.status());
        assertEquals(299, job.remainingUses());
    }

    @Test
    void cacheHitStillSpendsAUse() {
        String objectKey = "contracts/fixture-01.pdf";
        FakeDynamoDbClient db = new FakeDynamoDbClient();
        LicenseStore licenses = new LicenseStore(db, TABLE);
        licenses.create("LL-AAAA-BBBB", 300, "friend");

        for (String jobId : new String[] {"job-1", "job-2"}) {
            new AnalysisJobStore(db, TABLE).createPending(jobId);
            new AnalyzeWorkerHandler(
                    new FakeExtractTextInvoker(Map.of(objectKey, fixture01)), db, new MockContractAnalysisService())
                    .handleRequest(Map.of("jobId", jobId, "objectKey", objectKey, "licenseKey", "LL-AAAA-BBBB"), null);
        }

        assertEquals(298, licenses.find("LL-AAAA-BBBB").remainingUses());
    }

    @Test
    void failedAnalysisDoesNotSpendAUse() {
        FakeDynamoDbClient db = new FakeDynamoDbClient();
        LicenseStore licenses = new LicenseStore(db, TABLE);
        licenses.create("LL-AAAA-BBBB", 300, "friend");

        new AnalysisJobStore(db, TABLE).createPending("job-1");
        new AnalyzeWorkerHandler(
                new FakeExtractTextInvoker(Map.of(), false), db, new MockContractAnalysisService())
                .handleRequest(Map.of("jobId", "job-1", "objectKey", "contracts/scanned.pdf",
                        "licenseKey", "LL-AAAA-BBBB"), null);

        assertFailedWith(db, 422);
        assertEquals(300, licenses.find("LL-AAAA-BBBB").remainingUses());
    }

    /** Two jobs can be accepted against the last use; only the first to finish may take it. */
    @Test
    void jobFinishingAfterTheLastUseWasTakenFailsWith403() {
        String objectKey = "contracts/fixture-01.pdf";
        FakeDynamoDbClient db = new FakeDynamoDbClient();
        LicenseStore licenses = new LicenseStore(db, TABLE);
        licenses.create("LL-AAAA-BBBB", 1, "friend");

        for (String jobId : new String[] {"job-1", "job-2"}) {
            new AnalysisJobStore(db, TABLE).createPending(jobId);
            new AnalyzeWorkerHandler(
                    new FakeExtractTextInvoker(Map.of(objectKey, fixture01)), db, new MockContractAnalysisService())
                    .handleRequest(Map.of("jobId", jobId, "objectKey", objectKey, "licenseKey", "LL-AAAA-BBBB"), null);
        }

        AnalysisJobStore store = new AnalysisJobStore(db, TABLE);
        assertEquals(AnalysisJobStore.Status.DONE, store.get("job-1").status());
        assertEquals(AnalysisJobStore.Status.FAILED, store.get("job-2").status());
        assertEquals(403, store.get("job-2").errorStatusCode());
        assertNull(store.get("job-2").resultJson());
        assertEquals(0, licenses.find("LL-AAAA-BBBB").remainingUses());
    }

    // ---- per-key model override ---------------------------------------------------------------

    /** Records which model each call asked for, delegating the real work to the mock analyzer. */
    private static class ModelRecordingService extends MockContractAnalysisService {
        final java.util.List<String> models = new java.util.ArrayList<>();

        @Override
        public com.leaselens.model.AnalysisResult analyze(String contractText, String model) {
            models.add(model);
            return analyze(contractText);
        }
    }

    @Test
    void keyPinnedToAModelAnalyzesWithThatModelAndDoesNotShareTheDefaultCache() throws Exception {
        String objectKey = "contracts/fixture-01.pdf";
        FakeDynamoDbClient db = new FakeDynamoDbClient();
        new LicenseStore(db, TABLE).create("DEF_AAAA", 10, "default", null);
        new LicenseStore(db, TABLE).create("CLH5_BBBB", 10, "haiku", "anthropic/claude-haiku-5.5");
        ModelRecordingService service = new ModelRecordingService();

        for (String[] run : new String[][] {{"job-1", "DEF_AAAA"}, {"job-2", "CLH5_BBBB"}, {"job-3", "CLH5_BBBB"}}) {
            new AnalysisJobStore(db, TABLE).createPending(run[0]);
            new AnalyzeWorkerHandler(new FakeExtractTextInvoker(Map.of(objectKey, fixture01)), db, service)
                    .handleRequest(Map.of("jobId", run[0], "objectKey", objectKey, "licenseKey", run[1]), null);
        }

        // job-2 missed the default key's cache entry (own model, own entry); job-3 hit job-2's.
        assertEquals(java.util.Arrays.asList(null, "anthropic/claude-haiku-5.5"), service.models);
        AnalysisJobStore store = new AnalysisJobStore(db, TABLE);
        assertTrue(MAPPER.readTree(store.get("job-2").resultJson()).get("cachedAt").isNull());
        assertFalse(MAPPER.readTree(store.get("job-3").resultJson()).get("cachedAt").isNull());
    }

    // ---- spec/invariants.md: LIC-2, LIC-3, LIC-5, LIC-8, JOB-3, OUT-4, OUT-5 ---------------------

    private static final String OBJECT = "contracts/fixture-01.pdf";
    private static final String KEY = "LL-AAAA-BBBB";

    /** Counts model calls: what a duplicate delivery or a dead key must not cause. */
    private static class CountingService extends MockContractAnalysisService {
        int calls;

        @Override
        public com.leaselens.model.AnalysisResult analyze(String contractText) {
            calls++;
            return super.analyze(contractText);
        }
    }

    private static String deliver(FakeDynamoDbClient db, com.leaselens.service.ContractAnalysisService service,
                                  String text) {
        return new AnalyzeWorkerHandler(new FakeExtractTextInvoker(Map.of(OBJECT, text)), db, service)
                .handleRequest(Map.of("jobId", "job-1", "objectKey", OBJECT, "licenseKey", KEY), null);
    }

    private static FakeDynamoDbClient acceptedJobOnAKeyWith(int uses) {
        FakeDynamoDbClient db = new FakeDynamoDbClient();
        new LicenseStore(db, TABLE).create(KEY, uses, "friend");
        new AnalysisJobStore(db, TABLE).createPending("job-1");
        return db;
    }

    private static int usesLeft(FakeDynamoDbClient db) {
        return new LicenseStore(db, TABLE).find(KEY).remainingUses();
    }

    private static AnalysisJobStore.Job job(FakeDynamoDbClient db) {
        return new AnalysisJobStore(db, TABLE).get("job-1");
    }

    @Test
    void aFailedWriteOfTheResultKeepsTheUse() {
        FakeDynamoDbClient db = acceptedJobOnAKeyWith(5);
        db.failNextTransaction(new IllegalStateException("dynamo is down"));

        deliver(db, new MockContractAnalysisService(), fixture01);

        assertFailedWith(db, 500);
        assertEquals(5, usesLeft(db));
    }

    @Test
    void aSecondDeliveryChargesNothingCallsNoModelAndKeepsTheResult() {
        FakeDynamoDbClient db = acceptedJobOnAKeyWith(1);
        CountingService service = new CountingService();

        assertEquals("done", deliver(db, service, fixture01));
        // The first run took the last use: an unprotected second run would now record a failure.
        assertEquals("ignored", deliver(db, service, fixture01));

        assertEquals(1, service.calls);
        assertEquals(0, usesLeft(db));
        assertEquals(AnalysisJobStore.Status.DONE, job(db).status());
    }

    @Test
    void aSecondDeliveryWhileTheFirstIsRunningIsIgnored() {
        FakeDynamoDbClient db = acceptedJobOnAKeyWith(5);
        assertTrue(new AnalysisJobStore(db, TABLE).claim("job-1"));
        CountingService service = new CountingService();

        assertEquals("ignored", deliver(db, service, fixture01));

        assertEquals(0, service.calls);
        assertTrue(job(db).isPending());
    }

    @Test
    void aJobGivenUpAsDeadIsNotChargedWhenItsWorkerFinishesLate() {
        FakeDynamoDbClient db = acceptedJobOnAKeyWith(5);
        db.beforeNextTransaction(() -> new AnalysisJobStore(db, TABLE).markFailed("job-1", 500, "interrumpido"));

        assertEquals("ignored", deliver(db, new MockContractAnalysisService(), fixture01));

        assertFailedWith(db, 500);
        assertEquals(5, usesLeft(db));
    }

    @Test
    void anotherJobChargingInBetweenIsRetriedWithTheNewBalance() {
        FakeDynamoDbClient db = acceptedJobOnAKeyWith(5);
        db.beforeNextTransaction(() -> db.setAttributeForTest("license#" + KEY, "remainingUses",
                AttributeValue.builder().n("4").build()));

        assertEquals("done", deliver(db, new MockContractAnalysisService(), fixture01));

        assertEquals(3, usesLeft(db));
        assertEquals(3, job(db).remainingUses());
    }

    @Test
    void aKeyWithoutAStatusPaysLikeAnActiveOne() {
        FakeDynamoDbClient db = acceptedJobOnAKeyWith(5);
        db.setAttributeForTest("license#" + KEY, "status", null);

        assertEquals("done", deliver(db, new MockContractAnalysisService(), fixture01));

        assertEquals(4, usesLeft(db));
    }

    @Test
    void aKeyRevokedWhileTheJobRunsFailsSayingSo() {
        FakeDynamoDbClient db = acceptedJobOnAKeyWith(5);
        db.beforeNextTransaction(() -> db.setAttributeForTest("license#" + KEY, "status",
                AttributeValue.builder().s("revoked").build()));

        deliver(db, new MockContractAnalysisService(), fixture01);

        assertFailedWith(db, 403);
        assertTrue(job(db).errorMessage().contains("ya no está activa"), job(db).errorMessage());
        assertEquals(5, usesLeft(db));
    }

    @Test
    void aKeyThatCanNoLongerPayStopsTheJobBeforeTheModelCall() {
        FakeDynamoDbClient db = acceptedJobOnAKeyWith(0);
        CountingService service = new CountingService();

        deliver(db, service, fixture01);

        assertFailedWith(db, 403);
        assertEquals(0, service.calls);
    }

    @Test
    void aProviderErrorDoesNotReachTheUser() {
        FakeDynamoDbClient db = acceptedJobOnAKeyWith(5);

        deliver(db, contractText -> {
            throw new com.leaselens.service.ServiceException("LLM API error: HTTP 402");
        }, fixture01);

        assertFailedWith(db, 502);
        assertFalse(job(db).errorMessage().contains("LLM"), job(db).errorMessage());
    }

    @Test
    void severityIsAlwaysOneOfTheThreeKnownValues() throws Exception {
        FakeDynamoDbClient db = acceptedJobOnAKeyWith(5);

        deliver(db, contractText -> new com.leaselens.model.AnalysisResult("s", java.util.List.of(
                new com.leaselens.model.Finding("RED ", "", "a", "b", "c"),
                new com.leaselens.model.Finding("critical", "", "a", "b", "c"),
                new com.leaselens.model.Finding(null, null, null, null, null))), fixture01);

        JsonNode findings = MAPPER.readTree(job(db).resultJson()).get("findings");
        assertEquals("red", findings.get(0).get("severity").asText());
        assertEquals("yellow", findings.get(1).get("severity").asText());
        assertEquals("yellow", findings.get(2).get("severity").asText());
        assertEquals("", findings.get(2).get("clauseQuote").asText("null"));
    }

    @Test
    void aDocumentThatWasCutSaysSoFreshAndFromTheCache() throws Exception {
        String longText = fixture01 + " relleno".repeat(8_000);
        FakeDynamoDbClient db = acceptedJobOnAKeyWith(5);
        deliver(db, new MockContractAnalysisService(), longText);
        assertTrue(MAPPER.readTree(job(db).resultJson()).get("truncated").asBoolean());

        new AnalysisJobStore(db, TABLE).createPending("job-1");
        deliver(db, new MockContractAnalysisService(), longText);
        JsonNode cached = MAPPER.readTree(job(db).resultJson());
        assertFalse(cached.get("cachedAt").isNull());
        assertTrue(cached.get("truncated").asBoolean());

        FakeDynamoDbClient other = acceptedJobOnAKeyWith(5);
        deliver(other, new MockContractAnalysisService(), fixture01);
        assertFalse(MAPPER.readTree(job(other).resultJson()).get("truncated").asBoolean());
    }

    private static void assertFailedWith(FakeDynamoDbClient db, int expectedStatusCode) {
        AnalysisJobStore.Job job = new AnalysisJobStore(db, TABLE).get("job-1");
        assertNotNull(job, "worker must record the job outcome");
        assertEquals(AnalysisJobStore.Status.FAILED, job.status());
        assertEquals(expectedStatusCode, job.errorStatusCode());
    }
}
