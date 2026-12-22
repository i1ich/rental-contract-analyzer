package com.leaselens;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemResponse;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * In-memory fake for {@link DynamoDbClient}: getItem, putItem, updateItem and transactWriteItems.
 *
 * <p>Condition expressions are really evaluated, because the guarantees under test (a job settles
 * once, a use is charged once) live in them. The subset is what the code uses: {@code AND},
 * {@code OR}, parentheses, {@code attribute_not_exists(a)}, and {@code = > <} against a value.
 * Update expressions support {@code SET a = :v, ...}. Anything else throws.
 */
public class FakeDynamoDbClient implements DynamoDbClient {

    private final Map<String, Map<String, AttributeValue>> store = new HashMap<>();
    private Runnable beforeNextTransaction;
    private RuntimeException nextTransactionFailure;

    /** Keys of everything written so far; lets tests assert that a refused request wrote nothing. */
    public Set<String> getItemKeysForTest() {
        return store.keySet();
    }

    /** Runs {@code action} just before the next transaction, i.e. between its read and its write. */
    public void beforeNextTransaction(Runnable action) {
        this.beforeNextTransaction = action;
    }

    /** Makes the next transaction fail without writing anything. */
    public void failNextTransaction(RuntimeException failure) {
        this.nextTransactionFailure = failure;
    }

    /** Overwrites (or, with {@code null}, removes) one attribute, as an operator would by hand. */
    public void setAttributeForTest(String key, String attribute, AttributeValue value) {
        Map<String, AttributeValue> item = new HashMap<>(store.get(key));
        if (value == null) item.remove(attribute);
        else item.put(attribute, value);
        store.put(key, item);
    }

    @Override
    public synchronized GetItemResponse getItem(GetItemRequest request) {
        Map<String, AttributeValue> item = store.get(keyOf(request.key()));
        return item == null ? GetItemResponse.builder().build() : GetItemResponse.builder().item(item).build();
    }

    @Override
    public synchronized PutItemResponse putItem(PutItemRequest request) {
        if (!holds(request.conditionExpression(), store.get(keyOf(request.item())), Map.of(),
                request.expressionAttributeValues())) {
            throw conditionFailed();
        }
        store.put(keyOf(request.item()), request.item());
        return PutItemResponse.builder().build();
    }

    @Override
    public synchronized UpdateItemResponse updateItem(UpdateItemRequest request) {
        String key = keyOf(request.key());
        if (!holds(request.conditionExpression(), store.get(key), request.expressionAttributeNames(),
                request.expressionAttributeValues())) {
            throw conditionFailed();
        }
        store.put(key, updated(request.key(), store.get(key), request.updateExpression(),
                request.expressionAttributeValues()));
        return UpdateItemResponse.builder().build();
    }

    @Override
    public TransactWriteItemsResponse transactWriteItems(TransactWriteItemsRequest request) {
        if (beforeNextTransaction != null) {
            Runnable action = beforeNextTransaction;
            beforeNextTransaction = null;
            action.run();
        }
        if (nextTransactionFailure != null) {
            RuntimeException failure = nextTransactionFailure;
            nextTransactionFailure = null;
            throw failure;
        }
        synchronized (this) {
            List<CancellationReason> reasons = new ArrayList<>();
            boolean cancelled = false;
            for (TransactWriteItem write : request.transactItems()) {
                boolean ok = write.put() != null
                        ? holds(write.put().conditionExpression(), store.get(keyOf(write.put().item())),
                                write.put().expressionAttributeNames(), write.put().expressionAttributeValues())
                        : holds(write.update().conditionExpression(), store.get(keyOf(write.update().key())),
                                write.update().expressionAttributeNames(), write.update().expressionAttributeValues());
                cancelled |= !ok;
                reasons.add(CancellationReason.builder().code(ok ? "None" : "ConditionalCheckFailed").build());
            }
            if (cancelled) {
                throw TransactionCanceledException.builder().message("cancelled").cancellationReasons(reasons).build();
            }
            for (TransactWriteItem write : request.transactItems()) {
                if (write.put() != null) {
                    store.put(keyOf(write.put().item()), write.put().item());
                } else {
                    String key = keyOf(write.update().key());
                    store.put(key, updated(write.update().key(), store.get(key), write.update().updateExpression(),
                            write.update().expressionAttributeValues()));
                }
            }
            return TransactWriteItemsResponse.builder().build();
        }
    }

    private static String keyOf(Map<String, AttributeValue> item) {
        return item.get("contentHash").s();
    }

    private static ConditionalCheckFailedException conditionFailed() {
        return ConditionalCheckFailedException.builder().message("condition failed").build();
    }

    private static Map<String, AttributeValue> updated(Map<String, AttributeValue> key, Map<String, AttributeValue> item,
                                                       String expression, Map<String, AttributeValue> values) {
        if (!expression.startsWith("SET ")) throw new UnsupportedOperationException(expression);
        Map<String, AttributeValue> result = new HashMap<>(item == null ? key : item);
        for (String assignment : expression.substring(4).split(",")) {
            String[] sides = assignment.trim().split("\\s*=\\s*");
            if (!values.containsKey(sides[1])) throw new UnsupportedOperationException(assignment);
            result.put(sides[0], values.get(sides[1]));
        }
        return result;
    }

    // ---- condition expressions ----------------------------------------------------------------

    private static final Pattern TOKEN = Pattern.compile("attribute_not_exists|[#:]?\\w+|[()=<>]");

    private static boolean holds(String expression, Map<String, AttributeValue> item,
                                 Map<String, String> names, Map<String, AttributeValue> values) {
        if (expression == null) return true;
        List<String> tokens = new ArrayList<>();
        Matcher m = TOKEN.matcher(expression);
        while (m.find()) tokens.add(m.group());
        int[] at = {0};
        boolean result = or(tokens, at, item == null ? Map.of() : item, names, values);
        if (at[0] != tokens.size()) throw new UnsupportedOperationException(expression);
        return result;
    }

    private static boolean or(List<String> t, int[] at, Map<String, AttributeValue> item,
                              Map<String, String> names, Map<String, AttributeValue> values) {
        boolean result = and(t, at, item, names, values);
        while (at[0] < t.size() && t.get(at[0]).equals("OR")) {
            at[0]++;
            result |= and(t, at, item, names, values);
        }
        return result;
    }

    private static boolean and(List<String> t, int[] at, Map<String, AttributeValue> item,
                               Map<String, String> names, Map<String, AttributeValue> values) {
        boolean result = term(t, at, item, names, values);
        while (at[0] < t.size() && t.get(at[0]).equals("AND")) {
            at[0]++;
            result &= term(t, at, item, names, values);
        }
        return result;
    }

    private static boolean term(List<String> t, int[] at, Map<String, AttributeValue> item,
                                Map<String, String> names, Map<String, AttributeValue> values) {
        String token = t.get(at[0]++);
        if (token.equals("(")) {
            boolean result = or(t, at, item, names, values);
            at[0]++; // ")"
            return result;
        }
        if (token.equals("attribute_not_exists")) {
            String name = t.get(at[0] + 1);
            at[0] += 3; // "(" name ")"
            return !item.containsKey(names.getOrDefault(name, name));
        }
        AttributeValue left = item.get(names.getOrDefault(token, token));
        String operator = t.get(at[0]++);
        AttributeValue right = values.get(t.get(at[0]++));
        // As in DynamoDB, comparing a missing attribute is false.
        if (left == null) return false;
        if (left.n() == null || right.n() == null) {
            if (!operator.equals("=")) throw new UnsupportedOperationException(operator);
            return left.equals(right);
        }
        int order = new BigDecimal(left.n()).compareTo(new BigDecimal(right.n()));
        return switch (operator) {
            case "=" -> order == 0;
            case ">" -> order > 0;
            case "<" -> order < 0;
            default -> throw new UnsupportedOperationException(operator);
        };
    }

    @Override
    public String serviceName() {
        return "FakeDynamoDbClient";
    }

    @Override
    public void close() {
        // no-op
    }
}
