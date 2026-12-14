package restudio.resync.contract.canonical;

import restudio.resync.flow.canonical.CanonicalJson;
import restudio.resync.flow.canonical.CanonicalLimits;

import java.io.Serializable;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.AbstractCollection;
import java.util.AbstractList;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.Set;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.UnaryOperator;

public sealed interface JsonValue permits JsonValue.JsonNull, JsonValue.JsonBoolean, JsonValue.JsonNumber, JsonValue.JsonString, JsonValue.JsonArray, JsonValue.JsonObject {
    JsonNull NULL = new JsonNull();
    JsonBoolean TRUE = new JsonBoolean(true);
    JsonBoolean FALSE = new JsonBoolean(false);

    static JsonNull nullValue() {
        return NULL;
    }

    static JsonBoolean of(boolean value) {
        return value ? TRUE : FALSE;
    }

    static JsonNumber of(BigDecimal value) {
        return new JsonNumber(value);
    }

    static JsonNumber of(Number value) {
        return new JsonNumber(toDecimal(value));
    }

    static JsonString of(String value) {
        return new JsonString(value);
    }

    static JsonArray array(List<? extends JsonValue> values) {
        return new JsonArray(JsonArray.copy(values));
    }

    static JsonObject object(Map<String, ? extends JsonValue> values) {
        return new JsonObject(JsonObject.copy(values));
    }

    static JsonValue parse(byte[] input) {
        return CanonicalCodec.decode(input);
    }

    static JsonValue parse(String input) {
        return CanonicalCodec.decode(input);
    }

    static JsonValue fromJava(Object value) {
        return fromJava(value, new IdentityHashMap<>());
    }

    private static JsonValue fromJava(Object value, IdentityHashMap<Object, Boolean> active) {
        if (value == null) {
            return NULL;
        }
        if (value instanceof JsonValue jsonValue) {
            return jsonValue;
        }
        if (value instanceof String string) {
            return new JsonString(string);
        }
        if (value instanceof Character character) {
            return new JsonString(character.toString());
        }
        if (value instanceof UUID uuid) {
            return new JsonString(uuid.toString());
        }
        if (value instanceof Boolean booleanValue) {
            return new JsonBoolean(booleanValue);
        }
        if (value instanceof Number number) {
            return new JsonNumber(toDecimal(number));
        }
        if (value instanceof Map<?, ?> map) {
            enter(value, active);
            try {
                JsonObject.Builder converted = new JsonObject.Builder();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (!(entry.getKey() instanceof String key)) {
                        throw new IllegalArgumentException("Canonical object keys must be strings");
                    }
                    converted.put(key, fromJava(entry.getValue(), active));
                }
                return converted.build();
            } finally {
                active.remove(value);
            }
        }
        if (value instanceof Set<?> set) {
            enter(value, active);
            try {
                List<JsonValue> converted = new ArrayList<>(set.size());
                for (Object member : set) {
                    converted.add(fromJava(member, active));
                }
                converted.sort(JsonValue::compareCanonical);
                for (int index = 1; index < converted.size(); index++) {
                    if (converted.get(index - 1).equals(converted.get(index))) {
                        throw new IllegalArgumentException("Set contains canonically equal values");
                    }
                }
                return new JsonArray(converted);
            } finally {
                active.remove(value);
            }
        }
        if (value instanceof Iterable<?> iterable) {
            enter(value, active);
            try {
                List<JsonValue> converted = new ArrayList<>();
                for (Object member : iterable) {
                    converted.add(fromJava(member, active));
                }
                return new JsonArray(converted);
            } finally {
                active.remove(value);
            }
        }
        Object[] array = boxedArray(value);
        if (array != null) {
            enter(value, active);
            try {
                List<JsonValue> converted = new ArrayList<>(array.length);
                for (Object member : array) {
                    converted.add(fromJava(member, active));
                }
                return new JsonArray(converted);
            } finally {
                active.remove(value);
            }
        }
        throw new IllegalArgumentException("Unsupported canonical value");
    }

    private static void enter(Object value, IdentityHashMap<Object, Boolean> active) {
        if (active.put(value, Boolean.TRUE) != null) {
            throw new IllegalArgumentException("Canonical value graph contains a cycle");
        }
    }

    private static Object[] boxedArray(Object value) {
        if (value instanceof Object[] array) {
            return array;
        }
        if (value instanceof boolean[] array) {
            Object[] boxed = new Object[array.length];
            for (int index = 0; index < array.length; index++) {
                boxed[index] = array[index];
            }
            return boxed;
        }
        if (value instanceof byte[] array) {
            Object[] boxed = new Object[array.length];
            for (int index = 0; index < array.length; index++) {
                boxed[index] = array[index];
            }
            return boxed;
        }
        if (value instanceof short[] array) {
            Object[] boxed = new Object[array.length];
            for (int index = 0; index < array.length; index++) {
                boxed[index] = array[index];
            }
            return boxed;
        }
        if (value instanceof char[] array) {
            Object[] boxed = new Object[array.length];
            for (int index = 0; index < array.length; index++) {
                boxed[index] = array[index];
            }
            return boxed;
        }
        if (value instanceof int[] array) {
            Object[] boxed = new Object[array.length];
            for (int index = 0; index < array.length; index++) {
                boxed[index] = array[index];
            }
            return boxed;
        }
        if (value instanceof long[] array) {
            Object[] boxed = new Object[array.length];
            for (int index = 0; index < array.length; index++) {
                boxed[index] = array[index];
            }
            return boxed;
        }
        if (value instanceof float[] array) {
            Object[] boxed = new Object[array.length];
            for (int index = 0; index < array.length; index++) {
                boxed[index] = array[index];
            }
            return boxed;
        }
        if (value instanceof double[] array) {
            Object[] boxed = new Object[array.length];
            for (int index = 0; index < array.length; index++) {
                boxed[index] = array[index];
            }
            return boxed;
        }
        return null;
    }

    private static BigDecimal toDecimal(Number value) {
        Objects.requireNonNull(value, "Number is required");
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        if (value instanceof BigInteger integer) {
            return new BigDecimal(integer);
        }
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            return BigDecimal.valueOf(value.longValue());
        }
        if (value instanceof Float || value instanceof Double) {
            double floating = value.doubleValue();
            if (!Double.isFinite(floating)) {
                throw new IllegalArgumentException("Canonical numbers must be finite");
            }
            return BigDecimal.valueOf(floating);
        }
        try {
            return new BigDecimal(value.toString());
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("Unsupported number", exception);
        }
    }

    private static int compareCanonical(JsonValue left, JsonValue right) {
        return CanonicalJson.compareCodePoints(left.canonicalText(), right.canonicalText());
    }

    default String canonicalText() {
        return CanonicalJson.canonicalize(this);
    }

    default byte[] canonicalBytes() {
        return canonicalBytes(CanonicalLimits.standard());
    }

    default String canonicalText(CanonicalLimits limits) {
        return CanonicalJson.canonicalize(this, Objects.requireNonNull(limits, "Limits are required"));
    }

    default byte[] canonicalBytes(CanonicalLimits limits) {
        return CanonicalJson.canonicalBytes(this, Objects.requireNonNull(limits, "Limits are required"));
    }

    Object toJava();

    record JsonNull() implements JsonValue {
        @Override
        public Object toJava() {
            return null;
        }

        @Override
        public String toString() {
            return canonicalText();
        }
    }

    record JsonBoolean(boolean value) implements JsonValue {
        @Override
        public Object toJava() {
            return value;
        }

        @Override
        public String toString() {
            return canonicalText();
        }
    }

    record JsonNumber(BigDecimal value) implements JsonValue {
        public JsonNumber {
            Objects.requireNonNull(value, "Number is required");
            value = value.signum() == 0 ? BigDecimal.ZERO : value.stripTrailingZeros();
        }

        @Override
        public Object toJava() {
            return value;
        }

        @Override
        public String toString() {
            return canonicalText();
        }
    }

    record JsonString(String value) implements JsonValue {
        public JsonString {
            Objects.requireNonNull(value, "String is required");
            validateUnicode(value);
        }

        @Override
        public Object toJava() {
            return value;
        }

        @Override
        public String toString() {
            return canonicalText();
        }

        private static void validateUnicode(String value) {
            for (int index = 0; index < value.length(); index++) {
                char current = value.charAt(index);
                if (Character.isHighSurrogate(current)) {
                    if (index + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(index + 1))) {
                        throw new IllegalArgumentException("String contains an invalid Unicode surrogate");
                    }
                    index++;
                } else if (Character.isLowSurrogate(current)) {
                    throw new IllegalArgumentException("String contains an invalid Unicode surrogate");
                }
            }
        }
    }

    record JsonArray(List<JsonValue> values) implements JsonValue {
        private static final Elements EMPTY = new Elements(new JsonValue[0]);

        public JsonArray {
            Objects.requireNonNull(values, "Array values are required");
            values = values instanceof Elements ? values : copy(values);
        }

        private static Elements copy(List<? extends JsonValue> values) {
            if (values.isEmpty()) {
                return EMPTY;
            }
            Builder builder = new Builder(values.size());
            for (JsonValue value : values) {
                builder.add(value);
            }
            return builder.finish();
        }

        public static final class Builder {
            private JsonValue[] elements;
            private int size;

            public Builder() {
                this(0);
            }

            private Builder(int capacity) {
                elements = new JsonValue[capacity];
            }

            public void add(JsonValue value) {
                requireOpen();
                if (value == null) {
                    throw new IllegalArgumentException("Array values cannot be null");
                }
                if (size == elements.length) {
                    elements = Arrays.copyOf(elements, Math.max(4, Math.addExact(size, Math.max(1, size / 2))));
                }
                elements[size++] = value;
            }

            public boolean isEmpty() {
                requireOpen();
                return size == 0;
            }

            public JsonArray build() {
                return new JsonArray(finish());
            }

            private Elements finish() {
                requireOpen();
                if (size == 0) {
                    elements = null;
                    return EMPTY;
                }
                JsonValue[] owned = size == elements.length ? elements : Arrays.copyOf(elements, size);
                elements = null;
                return new Elements(owned);
            }

            private void requireOpen() {
                if (elements == null) {
                    throw new IllegalStateException("Array builder is closed");
                }
            }
        }

        private static final class Elements extends AbstractList<JsonValue> implements RandomAccess, Serializable {
            private final JsonValue[] elements;

            private Elements(JsonValue[] elements) {
                this.elements = elements;
            }

            @Override
            public JsonValue get(int index) {
                return elements[Objects.checkIndex(index, elements.length)];
            }

            @Override
            public int size() {
                return elements.length;
            }

            @Override
            public void replaceAll(UnaryOperator<JsonValue> operator) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void sort(Comparator<? super JsonValue> comparator) {
                throw new UnsupportedOperationException();
            }
        }

        @Override
        public Object toJava() {
            return values.stream().map(JsonValue::toJava).toList();
        }

        @Override
        public String toString() {
            return canonicalText();
        }
    }

    record JsonObject(Map<String, JsonValue> values) implements JsonValue {
        private static final Members EMPTY = new Members(new Object[0], null);

        public JsonObject {
            Objects.requireNonNull(values, "Object values are required");
            values = values instanceof Members ? values : copy(values);
        }

        private static Members copy(Map<String, ? extends JsonValue> values) {
            if (values.isEmpty()) {
                return EMPTY;
            }
            Builder builder = new Builder(values.size());
            for (Map.Entry<String, ? extends JsonValue> entry : values.entrySet()) {
                builder.put(entry.getKey(), entry.getValue());
            }
            return builder.finish();
        }

        public static final class Builder {
            private Object[] entries;
            private TreeMap<String, Integer> index;
            private int size;

            public Builder() {
                this(0);
            }

            private Builder(int capacity) {
                entries = new Object[Math.multiplyExact(capacity, 2)];
            }

            public boolean containsKey(String key) {
                requireOpen();
                Objects.requireNonNull(key, "Object key is required");
                if (index != null) {
                    return index.containsKey(key);
                }
                for (int offset = 0; offset < size * 2; offset += 2) {
                    if (key.equals(entries[offset])) {
                        return true;
                    }
                }
                return false;
            }

            public int size() {
                requireOpen();
                return size;
            }

            public void put(String key, JsonValue value) {
                requireOpen();
                Objects.requireNonNull(key, "Object key is required");
                JsonString.validateUnicode(key);
                Objects.requireNonNull(value, "Object value is required");
                if (containsKey(key)) {
                    throw new IllegalArgumentException("Object contains duplicate key: " + key);
                }
                if (size == 8) {
                    index = new TreeMap<>();
                    for (int entry = 0; entry < size; entry++) {
                        index.put((String) entries[entry * 2], entry);
                    }
                }
                if (size * 2 == entries.length) {
                    int capacity = Math.max(4, Math.addExact(size, Math.max(1, size / 2)));
                    entries = Arrays.copyOf(entries, Math.multiplyExact(capacity, 2));
                }
                if (index != null) {
                    index.put(key, size);
                }
                entries[size * 2] = key;
                entries[size * 2 + 1] = value;
                size++;
            }

            public JsonObject build() {
                return new JsonObject(finish());
            }

            private Members finish() {
                requireOpen();
                if (size == 0) {
                    entries = null;
                    index = null;
                    return EMPTY;
                }
                Object[] owned = size * 2 == entries.length ? entries : Arrays.copyOf(entries, size * 2);
                int[] lookup = null;
                if (index != null) {
                    lookup = new int[size];
                    int position = 0;
                    for (int entry : index.values()) {
                        lookup[position++] = entry;
                    }
                }
                entries = null;
                index = null;
                return new Members(owned, lookup);
            }

            private void requireOpen() {
                if (entries == null) {
                    throw new IllegalStateException("Object builder is closed");
                }
            }
        }

        private static final class Members extends AbstractMap<String, JsonValue> implements Serializable {
            private final Object[] entries;
            private final int[] lookup;

            private Members(Object[] entries, int[] lookup) {
                this.entries = entries;
                this.lookup = lookup;
            }

            @Override
            public int size() {
                return entries.length / 2;
            }

            @Override
            public JsonValue get(Object key) {
                if (!(key instanceof String string)) {
                    return null;
                }
                if (lookup == null) {
                    for (int offset = 0; offset < entries.length; offset += 2) {
                        if (string.equals(entries[offset])) {
                            return (JsonValue) entries[offset + 1];
                        }
                    }
                    return null;
                }
                int low = 0;
                int high = lookup.length - 1;
                while (low <= high) {
                    int middle = (low + high) >>> 1;
                    int offset = lookup[middle] * 2;
                    int order = string.compareTo((String) entries[offset]);
                    if (order == 0) {
                        return (JsonValue) entries[offset + 1];
                    }
                    if (order < 0) {
                        high = middle - 1;
                    } else {
                        low = middle + 1;
                    }
                }
                return null;
            }

            @Override
            public boolean containsKey(Object key) {
                return get(key) != null;
            }

            @Override
            public void forEach(BiConsumer<? super String, ? super JsonValue> action) {
                Objects.requireNonNull(action);
                for (int offset = 0; offset < entries.length; offset += 2) {
                    action.accept((String) entries[offset], (JsonValue) entries[offset + 1]);
                }
            }

            @Override
            public JsonValue put(String key, JsonValue value) {
                throw new UnsupportedOperationException();
            }

            @Override
            public JsonValue remove(Object key) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void putAll(Map<? extends String, ? extends JsonValue> map) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void clear() {
                throw new UnsupportedOperationException();
            }

            @Override
            public void replaceAll(BiFunction<? super String, ? super JsonValue, ? extends JsonValue> function) {
                throw new UnsupportedOperationException();
            }

            @Override
            public JsonValue putIfAbsent(String key, JsonValue value) {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean remove(Object key, Object value) {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean replace(String key, JsonValue oldValue, JsonValue newValue) {
                throw new UnsupportedOperationException();
            }

            @Override
            public JsonValue replace(String key, JsonValue value) {
                throw new UnsupportedOperationException();
            }

            @Override
            public JsonValue computeIfAbsent(String key, Function<? super String, ? extends JsonValue> mappingFunction) {
                throw new UnsupportedOperationException();
            }

            @Override
            public JsonValue computeIfPresent(String key, BiFunction<? super String, ? super JsonValue, ? extends JsonValue> remappingFunction) {
                throw new UnsupportedOperationException();
            }

            @Override
            public JsonValue compute(String key, BiFunction<? super String, ? super JsonValue, ? extends JsonValue> remappingFunction) {
                throw new UnsupportedOperationException();
            }

            @Override
            public JsonValue merge(String key, JsonValue value, BiFunction<? super JsonValue, ? super JsonValue, ? extends JsonValue> remappingFunction) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Set<String> keySet() {
                return new AbstractSet<>() {
                    @Override
                    public int size() {
                        return Members.this.size();
                    }

                    @Override
                    public boolean contains(Object key) {
                        return containsKey(key);
                    }

                    @Override
                    public Iterator<String> iterator() {
                        return new Iterator<>() {
                            private int offset;

                            @Override
                            public boolean hasNext() {
                                return offset < entries.length;
                            }

                            @Override
                            public String next() {
                                if (!hasNext()) {
                                    throw new NoSuchElementException();
                                }
                                String key = (String) entries[offset];
                                offset += 2;
                                return key;
                            }
                        };
                    }

                    @Override
                    public Spliterator<String> spliterator() {
                        return Spliterators.spliterator(iterator(), size(), Spliterator.ORDERED | Spliterator.DISTINCT);
                    }
                };
            }

            @Override
            public Collection<JsonValue> values() {
                return new AbstractCollection<>() {
                    @Override
                    public int size() {
                        return Members.this.size();
                    }

                    @Override
                    public Iterator<JsonValue> iterator() {
                        return new Iterator<>() {
                            private int offset = 1;

                            @Override
                            public boolean hasNext() {
                                return offset < entries.length;
                            }

                            @Override
                            public JsonValue next() {
                                if (!hasNext()) {
                                    throw new NoSuchElementException();
                                }
                                JsonValue value = (JsonValue) entries[offset];
                                offset += 2;
                                return value;
                            }
                        };
                    }

                    @Override
                    public Spliterator<JsonValue> spliterator() {
                        return Spliterators.spliterator(iterator(), size(), Spliterator.ORDERED);
                    }
                };
            }

            @Override
            public Set<Map.Entry<String, JsonValue>> entrySet() {
                return new AbstractSet<>() {
                    @Override
                    public int size() {
                        return Members.this.size();
                    }

                    @Override
                    public boolean contains(Object value) {
                        return value instanceof Map.Entry<?, ?> entry
                            && Objects.equals(get(entry.getKey()), entry.getValue()) && containsKey(entry.getKey());
                    }

                    @Override
                    public Spliterator<Map.Entry<String, JsonValue>> spliterator() {
                        return Spliterators.spliterator(iterator(), size(), Spliterator.ORDERED | Spliterator.DISTINCT);
                    }

                    @Override
                    public Iterator<Map.Entry<String, JsonValue>> iterator() {
                        return new Iterator<>() {
                            private int offset;

                            @Override
                            public boolean hasNext() {
                                return offset < entries.length;
                            }

                            @Override
                            public Map.Entry<String, JsonValue> next() {
                                if (!hasNext()) {
                                    throw new NoSuchElementException();
                                }
                                Map.Entry<String, JsonValue> entry = new SimpleImmutableEntry<>(
                                    (String) entries[offset], (JsonValue) entries[offset + 1]);
                                offset += 2;
                                return entry;
                            }
                        };
                    }
                };
            }
        }

        public Map<String, JsonValue> fields() {
            return values;
        }

        public boolean contains(String key) {
            return values.containsKey(Objects.requireNonNull(key, "Object key is required"));
        }

        public JsonValue value(String key) {
            return values.get(Objects.requireNonNull(key, "Object key is required"));
        }

        @Override
        public Object toJava() {
            LinkedHashMap<String, Object> converted = new LinkedHashMap<>();
            values.forEach((key, value) -> converted.put(key, value.toJava()));
            return Collections.unmodifiableMap(converted);
        }

        @Override
        public String toString() {
            return canonicalText();
        }
    }
}
