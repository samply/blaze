package blaze.fhir.spec.type.system;

import java.time.format.DateTimeParseException;

/**
 * Strict helpers for parsing the textual representation of System.Date and
 * System.DateTime values.
 * <p>
 * Other than {@link Integer#parseInt(CharSequence, int, int, int)}, the
 * helpers don't accept signs or non-ASCII digits.
 */
final class Parsing {

    private Parsing() {
    }

    static void checkLength(String s, int minLength, String type) {
        if (s.length() < minLength) {
            throw new DateTimeParseException("Text cannot be parsed to a " + type, s, s.length());
        }
    }

    static void checkSeparator(String s, int idx, char separator, String type) {
        if (s.charAt(idx) != separator) {
            throw new DateTimeParseException(String.format("Text cannot be parsed to a %s. Expected `%s` at index %d.",
                    type, separator, idx), s, idx);
        }
    }

    /**
     * Parses the ASCII digits between {@code beginIdx} (inclusive) and
     * {@code endIdx} (exclusive) of {@code s}.
     */
    static int parseDigits(String s, int beginIdx, int endIdx, String type) {
        int n = 0;
        for (int i = beginIdx; i < endIdx; i++) {
            char c = s.charAt(i);
            if (!isAsciiDigit(c)) {
                throw new DateTimeParseException(String.format("Text cannot be parsed to a %s. Expected a digit at index %d.",
                        type, i), s, i);
            }
            n = n * 10 + (c - '0');
        }
        return n;
    }

    /**
     * Returns the index of the first char at or after {@code i} which isn't an
     * ASCII digit or the length of {@code s}.
     */
    static int skipDigits(String s, int i) {
        while (i < s.length() && isAsciiDigit(s.charAt(i))) {
            i++;
        }
        return i;
    }

    private static boolean isAsciiDigit(char c) {
        return '0' <= c && c <= '9';
    }
}
