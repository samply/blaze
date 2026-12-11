package blaze.db.impl.index;

import java.nio.ByteBuffer;
import java.util.Arrays;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.util.Objects.requireNonNull;

/**
 * Functions decoding the keys of a value range of the SearchParamValueResource
 * or the CompartmentSearchParamValueResource index, which end with
 * {@code id | size(id) | hash-prefix}.
 * <p>
 * The keys are held in heap byte buffers with position zero and their limit at
 * the end of the key.
 */
public final class ValueRangeKeys {

    /**
     * The length of the shortest critical id.
     */
    public static final int MIN_CRITICAL_LENGTH = 45;

    /**
     * The length of the longest critical id.
     */
    public static final int MAX_CRITICAL_LENGTH = 63;

    private ValueRangeKeys() {
    }

    /**
     * Returns true if ids of {@code length} are critical.
     */
    public static boolean isCritical(int length) {
        return MIN_CRITICAL_LENGTH <= length && length <= MAX_CRITICAL_LENGTH;
    }

    /**
     * Returns true if {@code key} starts with {@code prefix}.
     */
    public static boolean startsWith(ByteBuffer key, byte[] prefix) {
        requireNonNull(key);
        requireNonNull(prefix);
        return prefix.length <= key.limit() &&
                Arrays.equals(key.array(), key.arrayOffset(), key.arrayOffset() + prefix.length,
                        prefix, 0, prefix.length);
    }

    private static int idSize(ByteBuffer key) {
        return SearchParamValueResource.idSize(key);
    }

    private static int idStart(ByteBuffer key) {
        return idStart(key, idSize(key));
    }

    private static int idStart(ByteBuffer key, int size) {
        return key.limit() - SearchParamValueResource.HASH_PREFIX_SIZE - 1 - size;
    }

    /**
     * Returns the id of {@code key}.
     */
    public static String id(ByteBuffer key) {
        requireNonNull(key);
        int size = idSize(key);
        return new String(key.array(), key.arrayOffset() + idStart(key, size), size, ISO_8859_1);
    }

    /**
     * Returns the hash prefix of {@code key}.
     */
    public static int hashPrefix(ByteBuffer key) {
        requireNonNull(key);
        return key.getInt(key.limit() - SearchParamValueResource.HASH_PREFIX_SIZE);
    }

    /**
     * Returns an index handle of {@code id}, the id of {@code key}, and the
     * hash prefix of {@code key}.
     */
    public static IndexHandle indexHandle(String id, ByteBuffer key) {
        requireNonNull(id);
        requireNonNull(key);
        return IndexHandle.of(id, hashPrefix(key));
    }

    /**
     * Returns {@code indexHandle} with the hash prefix of {@code key} added.
     */
    public static IndexHandle conjHashPrefix(IndexHandle indexHandle, ByteBuffer key) {
        requireNonNull(indexHandle);
        requireNonNull(key);
        return indexHandle.conj(hashPrefix(key));
    }

    /**
     * Compares the id of {@code key} with {@code id} like
     * {@link String#compareTo(String)} does.
     */
    public static int compareId(ByteBuffer key, String id) {
        requireNonNull(key);
        requireNonNull(id);
        int start = idStart(key);
        int size = idSize(key);
        int n = Math.min(size, id.length());
        for (int i = 0; i < n; i++) {
            int c = (key.get(start + i) & 0xFF) - id.charAt(i);
            if (c != 0) {
                return c;
            }
        }
        return size - id.length();
    }

    /**
     * Returns true if the id of {@code key} equals {@code id}.
     * <p>
     * Compares from the end, because consecutive ids in an index are sorted
     * and so tend to share a prefix.
     */
    public static boolean idEquals(ByteBuffer key, String id) {
        requireNonNull(key);
        requireNonNull(id);
        int size = idSize(key);
        if (size != id.length()) {
            return false;
        }
        byte[] array = key.array();
        int start = key.arrayOffset() + idStart(key, size);
        for (int i = size - 1; i >= 0; i--) {
            if ((array[start + i] & 0xFF) != id.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Compares the first {@code length} characters of {@code id} with
     * {@code other} like {@link String#compareTo(String)} does, without
     * creating the substring.
     */
    public static int comparePrefix(String id, int length, String other) {
        requireNonNull(id);
        requireNonNull(other);
        int n = Math.min(length, other.length());
        for (int i = 0; i < n; i++) {
            int c = id.charAt(i) - other.charAt(i);
            if (c != 0) {
                return c;
            }
        }
        return length - other.length();
    }

    /**
     * Returns the number of leading characters of {@code id} that the bytes of
     * {@code key} from {@code offset} on start with.
     */
    public static int commonPrefixLength(ByteBuffer key, int offset, String id) {
        requireNonNull(key);
        requireNonNull(id);
        int n = Math.min(id.length(), key.limit() - offset);
        int i = 0;
        while (i < n && (key.get(offset + i) & 0xFF) == id.charAt(i)) {
            i++;
        }
        return i;
    }

    /**
     * Returns the byte of {@code key} at {@code index} as unsigned int or -1
     * if {@code key} is shorter.
     */
    public static int byteAt(ByteBuffer key, int index) {
        requireNonNull(key);
        return index < key.limit() ? key.get(index) & 0xFF : -1;
    }
}
