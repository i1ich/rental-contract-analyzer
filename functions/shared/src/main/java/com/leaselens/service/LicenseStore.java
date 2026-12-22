package com.leaselens.service;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.Update;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Usage-limited license keys (T18): a key grants a fixed number of completed analyses.
 *
 * <p>Shares the {@code leaselens-analyses} DynamoDB table with the result cache, job records and
 * OCR cache, distinguished by a {@code "license#"}-prefixed partition key — the same convention as
 * {@code "job#"} and {@code "ocr#"}. Unlike those, license records carry no DynamoDB {@code ttl}
 * (the record must outlive the key so a status check can say "expired"). A key stops working by
 * running out of uses, or at its {@code expiresAt} (the next 15th after creation), which is
 * checked on every read rather than by any scheduled job.
 *
 * <p>Checking and charging are deliberately separate. {@link #find} is a cheap read used to turn
 * away bad keys before any OCR/LLM money is spent; {@link #spendOne} is the only thing that
 * decrements, and it only ever runs in the transaction that records a finished analysis — so a
 * failed analysis never costs the user a use.
 */
public class LicenseStore {

    static final String KEY_PREFIX = "license#";
    private static final String ACTIVE = "active";

    public enum Status { ACTIVE, EXHAUSTED, REVOKED }

    /** What a key amounts to at a given moment, for the gate and for {@code /license-status} alike. */
    public enum State { ACTIVE, EXHAUSTED, EXPIRED, REVOKED }

    /** Immutable snapshot of a license record. */
    public record License(int totalUses, int remainingUses, Status status, String model, Instant expiresAt) {
        /**
         * True once {@code expiresAt} has been reached. A record with no {@code expiresAt} (keys
         * issued before monthly expiry existed) never expires on its own; give it one with the
         * backfill command in docs/DEPLOYMENT.md.
         */
        public boolean isExpired(Instant now) {
            return expiresAt != null && !now.isBefore(expiresAt);
        }

        /**
         * True if a finished analysis may be charged to this key. Expiry is deliberately not part of
         * it: a job accepted before the key expired still completes.
         */
        public boolean isChargeable() {
            return status == Status.ACTIVE && remainingUses > 0;
        }

        /** A key can start a new analysis only if it is active, unexpired and has uses left. */
        public boolean isUsable(Instant now) {
            return state(now) == State.ACTIVE;
        }

        /** The most permanent reason wins: a new key fixes "expired", nothing fixes "revoked". */
        public State state(Instant now) {
            if (status == Status.REVOKED) return State.REVOKED;
            if (isExpired(now)) return State.EXPIRED;
            return isChargeable() ? State.ACTIVE : State.EXHAUSTED;
        }

        public boolean isUsable() {
            return isUsable(Instant.now());
        }
    }

    /**
     * The next 15th of a month, 00:00 UTC, strictly after {@code from}'s date: from the 1st-14th
     * that is this month's 15th, from the 15th onwards it is next month's. So a key created
     * 2026-11-18 expires 2026-12-15 and one created 2026-11-10 expires 2026-11-15. The same rule is
     * implemented in scripts/new-license-key.ps1.
     */
    public static Instant nextExpiry(Instant from) {
        LocalDate day = from.atZone(ZoneOffset.UTC).toLocalDate();
        LocalDate fifteenth = day.withDayOfMonth(15);
        if (day.getDayOfMonth() >= 15) {
            fifteenth = fifteenth.plusMonths(1);
        }
        return fifteenth.atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    private final DynamoDbClient dynamoDb;
    private final String tableName;

    public LicenseStore(DynamoDbClient dynamoDb, String tableName) {
        this.dynamoDb = dynamoDb;
        this.tableName = tableName;
    }

    /**
     * The first four characters of a key, lower-cased as the key was issued ({@code def_},
     * {@code clh5}, ...). Safe to log: it is the issuing prefix, not the secret part, and it is
     * what makes a log line attributable to "whose key" without exposing the key itself.
     */
    public static String keyPrefix(String key) {
        String normalized = normalize(key);
        if (normalized == null || normalized.isEmpty()) return null;
        return normalized.substring(0, Math.min(4, normalized.length())).toLowerCase(Locale.ROOT);
    }

    /** Keys are generated upper-case; be forgiving about whitespace and case when users retype them. */
    public static String normalize(String key) {
        return key == null ? null : key.trim().toUpperCase(Locale.ROOT);
    }

    /** Returns the license, or {@code null} if no such key exists. */
    public License find(String key) {
        requireTable();
        Map<String, AttributeValue> item = dynamoDb.getItem(GetItemRequest.builder()
                        .tableName(tableName)
                        .key(partitionKey(key))
                        .build())
                .item();
        if (item == null || item.isEmpty()
                || item.get("remainingUses") == null || item.get("totalUses") == null) {
            return null;
        }
        AttributeValue statusAttr = item.get("status");
        Status status = parseStatus(statusAttr == null ? null : statusAttr.s());
        return new License(
                Integer.parseInt(item.get("totalUses").n()),
                Integer.parseInt(item.get("remainingUses").n()),
                status,
                item.get("model") == null ? null : item.get("model").s(),
                item.get("expiresAt") == null || item.get("expiresAt").s() == null
                        ? null : Instant.parse(item.get("expiresAt").s()));
    }

    /**
     * The write that spends one use, for the caller to put in the same transaction as the job's
     * result: a use is charged if and only if that result is recorded.
     *
     * <p>Conditional on the balance still being {@code seenRemaining} (so the caller knows the exact
     * balance afterwards, and the count can never go below zero) and on the key not having been
     * revoked meanwhile. "Usable" means the same here as in {@link #find}: a record without a
     * {@code status} is active.
     */
    public TransactWriteItem spendOne(String key, int seenRemaining) {
        requireTable();
        if (seenRemaining <= 0) {
            throw new IllegalArgumentException("no uses left to spend");
        }
        return TransactWriteItem.builder().update(Update.builder()
                .tableName(tableName)
                .key(partitionKey(key))
                .updateExpression("SET remainingUses = :left, lastUsedAt = :now")
                .conditionExpression("remainingUses = :seen AND (attribute_not_exists(#st) OR #st = :active)")
                .expressionAttributeNames(Map.of("#st", "status"))
                .expressionAttributeValues(Map.of(
                        ":left", number(seenRemaining - 1),
                        ":seen", number(seenRemaining),
                        ":active", AttributeValue.builder().s(ACTIVE).build(),
                        ":now", AttributeValue.builder().s(Instant.now().toString()).build()))
                .build()).build();
    }

    /** Creates a new active license on the default model. */
    public void create(String key, int totalUses, String ownerLabel) {
        create(key, totalUses, ownerLabel, null);
    }

    /**
     * Creates a new active license. Fails if the key already exists, so a key is never
     * overwritten. {@code model} is an OpenRouter model id that overrides the configured default
     * for analyses run with this key (for trying weaker/cheaper models), or {@code null}.
     * The model lives on the record, never derived from the key's text: a prefix is only a label.
     */
    public void create(String key, int totalUses, String ownerLabel, String model) {
        create(key, totalUses, ownerLabel, model, nextExpiry(Instant.now()));
    }

    /** As above, with an explicit expiry ({@code null} = never expires). */
    public void create(String key, int totalUses, String ownerLabel, String model, Instant expiresAt) {
        requireTable();
        Map<String, AttributeValue> item = new HashMap<>(partitionKey(key));
        item.put("totalUses", number(totalUses));
        item.put("remainingUses", number(totalUses));
        item.put("status", AttributeValue.builder().s("active").build());
        item.put("ownerLabel", AttributeValue.builder().s(ownerLabel == null ? "" : ownerLabel).build());
        item.put("createdAt", AttributeValue.builder().s(Instant.now().toString()).build());
        if (expiresAt != null) {
            item.put("expiresAt", AttributeValue.builder().s(expiresAt.toString()).build());
        }
        if (model != null && !model.isBlank()) {
            item.put("model", AttributeValue.builder().s(model.trim()).build());
        }
        dynamoDb.putItem(PutItemRequest.builder()
                .tableName(tableName)
                .item(item)
                .conditionExpression("attribute_not_exists(contentHash)")
                .build());
    }

    /**
     * No status means active. Anything but the exact value written by {@link #create} is refused:
     * records are edited by hand, and a typo must not leave a key half-working (accepted by the
     * gate, refused by {@link #spendOne} after the model call has been paid for).
     */
    private static Status parseStatus(String value) {
        if (value == null || ACTIVE.equals(value)) return Status.ACTIVE;
        return "exhausted".equalsIgnoreCase(value) ? Status.EXHAUSTED : Status.REVOKED;
    }

    private static Map<String, AttributeValue> partitionKey(String key) {
        return Map.of("contentHash", AttributeValue.builder().s(KEY_PREFIX + normalize(key)).build());
    }

    private static AttributeValue number(int value) {
        return AttributeValue.builder().n(String.valueOf(value)).build();
    }

    private void requireTable() {
        if (tableName == null || tableName.isBlank()) {
            throw new IllegalStateException("TABLE_NAME environment variable is not set");
        }
    }
}
