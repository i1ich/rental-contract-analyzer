package com.leaselens;

import com.leaselens.service.AnalysisJobStore;
import com.leaselens.service.LicenseStore;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LicenseStoreTest {

    private static final String TABLE = "leaselens-analyses-test";

    @Test
    void findReturnsNullForAnUnknownKey() {
        assertNull(new LicenseStore(new FakeDynamoDbClient(), TABLE).find("LL-NOPE"));
    }

    @Test
    void aNewLicenseIsActiveWithAllItsUses() {
        LicenseStore store = new LicenseStore(new FakeDynamoDbClient(), TABLE);
        store.create("LL-AAAA-BBBB", 300, "friend");

        LicenseStore.License license = store.find("LL-AAAA-BBBB");
        assertEquals(300, license.totalUses());
        assertEquals(300, license.remainingUses());
        assertTrue(license.isUsable());
    }

    @Test
    void lookupIgnoresCaseAndSurroundingWhitespace() {
        LicenseStore store = new LicenseStore(new FakeDynamoDbClient(), TABLE);
        store.create("LL-AAAA-BBBB", 5, "friend");

        assertTrue(store.find("  ll-aaaa-bbbb ").isUsable());
    }

    @Test
    void keyPrefixIsTheFirstFourCharactersInTheIssuedCase() {
        assertEquals("def_", LicenseStore.keyPrefix("DEF_ABCD1234"));
        assertEquals("clh5", LicenseStore.keyPrefix(" clh55_abcd1234 "));
        assertEquals("gpt5", LicenseStore.keyPrefix("gpt56l_abcd1234"));
        assertNull(LicenseStore.keyPrefix(null));
        assertNull(LicenseStore.keyPrefix("  "));
    }

    @Test
    void modelIsStoredOnTheLicenseAndAbsentByDefault() {
        LicenseStore store = new LicenseStore(new FakeDynamoDbClient(), TABLE);
        store.create("DEF_AAAA", 5, "default");
        store.create("CLH5_BBBB", 5, "haiku", "anthropic/claude-haiku-5.5");

        assertNull(store.find("DEF_AAAA").model());
        assertEquals("anthropic/claude-haiku-5.5", store.find("clh5_bbbb").model());
    }

    /** Finishes a new job on the key, the only way a use is ever spent. */
    private static AnalysisJobStore.Completion finishAJob(FakeDynamoDbClient db, String jobId) {
        AnalysisJobStore jobs = new AnalysisJobStore(db, TABLE);
        jobs.createPending(jobId);
        return jobs.markDoneAndCharge(jobId, "{}", new LicenseStore(db, TABLE), "LL-AAAA-BBBB");
    }

    @Test
    void eachFinishedJobSpendsOneUseAndReportsWhatIsLeft() {
        FakeDynamoDbClient db = new FakeDynamoDbClient();
        LicenseStore store = new LicenseStore(db, TABLE);
        store.create("LL-AAAA-BBBB", 3, "friend");

        assertEquals(2, finishAJob(db, "job-1").remainingUses());
        assertEquals(1, finishAJob(db, "job-2").remainingUses());
        assertEquals(1, store.find("LL-AAAA-BBBB").remainingUses());
    }

    @Test
    void theCountNeverGoesBelowZero() {
        FakeDynamoDbClient db = new FakeDynamoDbClient();
        LicenseStore store = new LicenseStore(db, TABLE);
        store.create("LL-AAAA-BBBB", 1, "friend");

        assertEquals(AnalysisJobStore.Charge.CHARGED, finishAJob(db, "job-1").charge());
        assertEquals(AnalysisJobStore.Charge.REFUSED, finishAJob(db, "job-2").charge());
        LicenseStore.License license = store.find("LL-AAAA-BBBB");
        assertEquals(0, license.remainingUses());
        assertFalse(license.isUsable());
    }

    @Test
    void jobsFinishingAtTheSameTimeSpendExactlyTheUsesThereAre() throws Exception {
        FakeDynamoDbClient db = new FakeDynamoDbClient();
        LicenseStore store = new LicenseStore(db, TABLE);
        store.create("LL-AAAA-BBBB", 3, "friend");

        var pool = java.util.concurrent.Executors.newFixedThreadPool(6);
        try {
            var results = pool.invokeAll(java.util.stream.IntStream.range(0, 6)
                    .<java.util.concurrent.Callable<AnalysisJobStore.Charge>>mapToObj(
                            i -> () -> finishAJob(db, "job-" + i).charge())
                    .toList());
            int charged = 0;
            for (var result : results) {
                if (result.get() == AnalysisJobStore.Charge.CHARGED) charged++;
            }
            assertEquals(3, charged);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(0, store.find("LL-AAAA-BBBB").remainingUses());
    }

    @Test
    void anUnknownKeyCannotPay() {
        assertEquals(AnalysisJobStore.Charge.REFUSED, finishAJob(new FakeDynamoDbClient(), "job-1").charge());
    }

    /** The gate and the charge must agree on every status an operator might leave in the record. */
    @Test
    void aStatusIsEitherActiveForBothTheGateAndTheChargeOrForNeither() {
        for (String status : new String[] {null, "active", "ACTIVE", "revoked", "Revoked", "exhausted", "typo"}) {
            FakeDynamoDbClient db = new FakeDynamoDbClient();
            LicenseStore store = new LicenseStore(db, TABLE);
            store.create("LL-AAAA-BBBB", 5, "friend");
            db.setAttributeForTest("license#LL-AAAA-BBBB", "status",
                    status == null ? null : AttributeValue.builder().s(status).build());

            boolean passesTheGate = store.find("LL-AAAA-BBBB").isUsable();
            boolean pays = finishAJob(db, "job-1").charge() == AnalysisJobStore.Charge.CHARGED;
            assertEquals(passesTheGate, pays, "status " + status);
        }
    }

    @Test
    void creatingAKeyThatExistsDoesNotOverwriteIt() {
        FakeDynamoDbClient db = new FakeDynamoDbClient();
        LicenseStore store = new LicenseStore(db, TABLE);
        store.create("LL-AAAA-BBBB", 3, "friend");

        assertThrows(ConditionalCheckFailedException.class, () -> store.create("LL-AAAA-BBBB", 300, "other"));
        assertEquals(3, store.find("LL-AAAA-BBBB").totalUses());
    }

    // ---- monthly expiry ---------------------------------------------------------------------

    @Test
    void nextExpiryIsTheNextFifteenthAtMidnightUtc() {
        // The two examples from the todo note.
        assertEquals(Instant.parse("2026-12-15T00:00:00Z"), LicenseStore.nextExpiry(Instant.parse("2026-11-18T09:30:00Z")));
        assertEquals(Instant.parse("2026-11-15T00:00:00Z"), LicenseStore.nextExpiry(Instant.parse("2026-11-10T09:30:00Z")));
        // Edges: first day of the month, the 14th, and the 15th itself (strictly after -> next month).
        assertEquals(Instant.parse("2026-11-15T00:00:00Z"), LicenseStore.nextExpiry(Instant.parse("2026-11-01T00:00:00Z")));
        assertEquals(Instant.parse("2026-11-15T00:00:00Z"), LicenseStore.nextExpiry(Instant.parse("2026-11-14T23:59:59Z")));
        assertEquals(Instant.parse("2026-12-15T00:00:00Z"), LicenseStore.nextExpiry(Instant.parse("2026-11-15T00:00:00Z")));
        // Year rollover.
        assertEquals(Instant.parse("2027-01-15T00:00:00Z"), LicenseStore.nextExpiry(Instant.parse("2026-12-20T12:00:00Z")));
    }

    @Test
    void aNewLicenseGetsTheNextFifteenthAsItsExpiry() {
        LicenseStore store = new LicenseStore(new FakeDynamoDbClient(), TABLE);
        Instant before = Instant.now();
        store.create("LL-AAAA-BBBB", 300, "friend");

        Instant expiresAt = store.find("LL-AAAA-BBBB").expiresAt();
        assertEquals(15, expiresAt.atZone(java.time.ZoneOffset.UTC).getDayOfMonth());
        assertTrue(expiresAt.isAfter(before));
        assertEquals(LicenseStore.nextExpiry(before), expiresAt);
    }

    @Test
    void aKeyIsUsableBeforeItsExpiryAndRejectedAfter() {
        LicenseStore store = new LicenseStore(new FakeDynamoDbClient(), TABLE);
        Instant expiry = Instant.parse("2026-12-15T00:00:00Z");
        store.create("LL-AAAA-BBBB", 300, "friend", null, expiry);
        LicenseStore.License license = store.find("LL-AAAA-BBBB");

        assertTrue(license.isUsable(expiry.minusSeconds(1)));
        assertFalse(license.isExpired(expiry.minusSeconds(1)));
        assertFalse(license.isUsable(expiry), "valid strictly before expiresAt");
        assertTrue(license.isExpired(expiry));
        assertFalse(license.isUsable(expiry.plusSeconds(86_400)));
        // Uses are untouched by expiry: the record still says what was left.
        assertEquals(300, license.remainingUses());
    }

    @Test
    void aRegeneratedKeyWorksAgainWhileTheOldOneStaysExpired() {
        LicenseStore store = new LicenseStore(new FakeDynamoDbClient(), TABLE);
        store.create("USR1_OLD", 300, "me", null, Instant.parse("2026-11-15T00:00:00Z"));
        Instant afterTheFifteenth = Instant.parse("2026-11-18T12:00:00Z");
        store.create("USR1_NEW", 300, "me", null, LicenseStore.nextExpiry(afterTheFifteenth));

        assertFalse(store.find("USR1_OLD").isUsable(afterTheFifteenth));
        assertTrue(store.find("USR1_NEW").isUsable(afterTheFifteenth));
    }

    @Test
    void aLegacyRecordWithoutExpiresAtNeverExpires() {
        LicenseStore store = new LicenseStore(new FakeDynamoDbClient(), TABLE);
        store.create("LEGACY", 300, "me", null, null);

        LicenseStore.License license = store.find("LEGACY");
        assertNull(license.expiresAt());
        assertTrue(license.isUsable(Instant.parse("2099-01-01T00:00:00Z")));
    }
}
