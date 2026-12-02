package blaze.fhir.spec.type.system;

import clojure.lang.Keyword;
import clojure.lang.RT;
import com.fasterxml.jackson.core.JsonGenerator;
import com.google.common.hash.PrimitiveSink;

import java.io.IOException;
import java.time.*;
import java.time.chrono.IsoChronology;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoField;
import java.time.temporal.Temporal;
import java.time.temporal.ValueRange;

import static blaze.fhir.spec.type.Base.MEM_SIZE_OBJECT_HEADER;
import static blaze.fhir.spec.type.Base.MEM_SIZE_REFERENCE;
import static blaze.fhir.spec.type.system.Parsing.*;
import static java.time.format.DateTimeFormatter.ISO_LOCAL_DATE;
import static java.util.Objects.requireNonNull;

public interface DateTime extends JavaSystemType, Temporal {

    byte HASH_MARKER = 6;

    DateTimeFormatter LOCAL_DATE_TIME = new DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .append(ISO_LOCAL_DATE)
            .appendLiteral('T')
            .append(Times.LOCAL_TIME)
            .toFormatter()
            .withResolverStyle(ResolverStyle.STRICT)
            .withChronology(IsoChronology.INSTANCE);

    DateTimeFormatter DATE_TIME = new DateTimeFormatterBuilder()
            .append(LOCAL_DATE_TIME)
            .appendOffsetId()
            .toFormatter()
            .withResolverStyle(ResolverStyle.STRICT)
            .withChronology(IsoChronology.INSTANCE);

    Keyword TYPE = RT.keyword("system", "date-time");

    String NAME = "DateTime";

    ValueRange YEAR_RANGE = ValueRange.of(1, 9999);

    /**
     * Memory size LocalDate.
     * <p>
     * 8 byte - object header
     * 4 byte - year
     * 2 byte - month
     * 2 byte - day
     */
    int MEM_SIZE_OBJECT_LOCAL_DATE = MEM_SIZE_OBJECT_HEADER + 8;

    /**
     * Memory size LocalDate.
     * <p>
     * 8 byte - object header
     * 1 byte - hour
     * 1 byte - minute
     * 1 byte - second
     * 4 byte - nano
     */
    int MEM_SIZE_OBJECT_LOCAL_TIME = MEM_SIZE_OBJECT_HEADER + 8;

    /**
     * Memory size LocalDateTime.
     * <p>
     * 8 byte - object header
     * 4 or 8 byte - LocalDate reference
     * 4 or 8 byte - LocalTime reference
     */
    int MEM_SIZE_OBJECT_LOCAL_DATE_TIME = MEM_SIZE_OBJECT_HEADER + 2 * MEM_SIZE_REFERENCE + MEM_SIZE_OBJECT_LOCAL_DATE +
            MEM_SIZE_OBJECT_LOCAL_TIME;

    /**
     * Memory size OffsetDateTime.
     * <p>
     * 8 byte - object header
     * 4 or 8 byte - LocalDateTime reference
     * 4 or 8 byte - ZoneOffset reference (shared)
     */
    int MEM_SIZE_OBJECT_OFFSET_DATE_TIME = MEM_SIZE_OBJECT_HEADER + 2 * MEM_SIZE_REFERENCE + MEM_SIZE_OBJECT_LOCAL_DATE_TIME;

    /**
     * Obtains an instance of {@code DateTimeYear}, {@code DateTimeYearMonth},
     * {@code DateTimeDate}, {@code LocalDateTime} or {@code OffsetDateTime}
     * from a text string such as {@code 2007}, {@code 2007-12},
     * {@code 2007-12-03}, {@code 2007-12-03T10:15:30} or
     * {@code 2007-12-03T10:15:30+01:00} .
     * <p>
     * The string must represent a valid date-time. All components have to
     * consist of ASCII digits only, the separators have to be at their
     * expected positions, the year has to be in the range 1 to 9999 and the
     * fraction of the second can have at most 9 digits.
     *
     * @param s the text to parse such as "2007-12-03T10:15:30+01:00", not null
     * @return the parsed offset or local date-time, not null
     * @throws DateTimeException if the text cannot be parsed
     */
    static Temporal parse(String s) {
        requireNonNull(s);
        int length = s.length();
        if (length < 4) {
            throw new DateTimeParseException("Text cannot be parsed to a DateTime", s, 0);
        }

        int year = parseDigits(s, 0, 4, NAME);
        if (length == 4) {
            return DateTimeYear.of(year);
        }
        YEAR_RANGE.checkValidValue(year, ChronoField.YEAR);

        checkLength(s, 7, NAME);
        checkSeparator(s, 4, '-', NAME);
        int month = parseDigits(s, 5, 7, NAME);
        if (length == 7) {
            return DateTimeYearMonth.of(year, month);
        }

        checkLength(s, 10, NAME);
        checkSeparator(s, 7, '-', NAME);
        int day = parseDigits(s, 8, 10, NAME);
        if (length == 10) {
            return DateTimeDate.of(year, month, day);
        }
        var date = LocalDate.of(year, month, day);

        checkLength(s, 13, NAME);
        checkSeparator(s, 10, 'T', NAME);
        int hour = parseDigits(s, 11, 13, NAME);
        if (length == 13) {
            return LocalDateTime.of(date, LocalTime.of(hour, 0));
        }

        if (isOffsetStart(s.charAt(13))) {
            var offset = parseOffset(s, 13);
            return OffsetDateTime.of(date, LocalTime.of(hour, 0), offset);
        }

        checkLength(s, 16, NAME);
        checkSeparator(s, 13, ':', NAME);
        int minute = parseDigits(s, 14, 16, NAME);
        if (length == 16) {
            return LocalDateTime.of(date, LocalTime.of(hour, minute));
        }

        if (s.charAt(16) != ':') {
            var offset = parseOffset(s, 16);
            return OffsetDateTime.of(date, LocalTime.of(hour, minute), offset);
        }

        checkLength(s, 19, NAME);
        int second = parseDigits(s, 17, 19, NAME);
        if (length == 19) {
            return LocalDateTime.of(date, LocalTime.of(hour, minute, second));
        }

        int endIdx;
        LocalTime time;
        if (s.charAt(19) == '.') {
            endIdx = skipDigits(s, 20);
            if (endIdx == 20 || endIdx > 29) {
                throw new DateTimeParseException("Text cannot be parsed to a DateTime. Expected 1 to 9 fraction digits.", s, 20);
            }
            int nano = parseDigits(s, 20, endIdx, NAME) * pow10(29 - endIdx);
            time = LocalTime.of(hour, minute, second, nano);
        } else {
            endIdx = 19;
            time = LocalTime.of(hour, minute, second);
        }

        if (length == endIdx) {
            return LocalDateTime.of(date, time);
        } else {
            var offset = parseOffset(s, endIdx);
            return OffsetDateTime.of(date, time, offset);
        }
    }

    private static int pow10(int i) {
        int n = 1;
        while (i > 0) {
            n = n * 10;
            i--;
        }
        return n;
    }

    private static boolean isOffsetStart(char c) {
        return c == 'Z' || c == '+' || c == '-';
    }

    private static ZoneOffset parseOffset(String s, int idx) {
        char c = s.charAt(idx);
        if (c == '+' || c == '-') {
            if (s.length() < idx + 6) {
                throw new DateTimeParseException("Text cannot be parsed to a DateTime", s, idx + 1);
            }
            int hour = parseDigits(s, idx + 1, idx + 3, NAME);
            checkSeparator(s, idx + 3, ':', NAME);
            int minute = parseDigits(s, idx + 4, idx + 6, NAME);
            if (s.length() == idx + 6) {
                return c == '+'
                        ? ZoneOffset.ofHoursMinutes(hour, minute)
                        : ZoneOffset.ofHoursMinutes(-hour, -minute);
            } else {
                throw new DateTimeParseException("Text cannot be parsed to a DateTime.", s, idx + 6);
            }
        }
        if (c == 'Z') {
            if (s.length() == idx + 1) {
                return ZoneOffset.UTC;
            } else {
                throw new DateTimeParseException("Text cannot be parsed to a DateTime.", s, idx + 1);
            }
        }
        throw new DateTimeParseException("Text cannot be parsed to a DateTime. Expected one of `+`, `-` or `Z`.", s, idx);
    }

    @SuppressWarnings("UnstableApiUsage")
    static void hashInto(Temporal value, PrimitiveSink sink) {
        if (value instanceof JavaSystemType systemType) {
            systemType.hashInto(sink);
        }
        if (value instanceof LocalDateTime dateTime) {
            sink.putByte(HASH_MARKER);
            sink.putInt(dateTime.getYear());
            sink.putInt(dateTime.getMonthValue());
            sink.putInt(dateTime.getDayOfMonth());
            sink.putInt(dateTime.getHour());
            sink.putInt(dateTime.getMinute());
            sink.putInt(dateTime.getSecond());
            sink.putInt(dateTime.getNano());
        }
        if (value instanceof OffsetDateTime dateTime) {
            hashInto(dateTime.toLocalDateTime(), sink);
            sink.putInt(dateTime.getOffset().getTotalSeconds());
        }
    }

    static int memSize(Temporal value) {
        if (value == null) return 0;
        return switch (value) {
            case JavaSystemType systemType -> systemType.memSize();
            case LocalDateTime x -> MEM_SIZE_OBJECT_LOCAL_DATE_TIME;
            case OffsetDateTime x -> MEM_SIZE_OBJECT_OFFSET_DATE_TIME;
            default -> 0;
        };
    }

    static String toString(Temporal value) {
        return switch (value) {
            case LocalDateTime dateTime -> LOCAL_DATE_TIME.format(dateTime);
            case OffsetDateTime dateTime -> DATE_TIME.format(dateTime);
            default -> value.toString();
        };
    }

    static void writeTo(Temporal value, JsonGenerator generator) throws IOException {
        switch (value) {
            case LocalDateTime dateTime -> {
                var appendable = new AsciiByteArrayAppendable(29);
                LOCAL_DATE_TIME.formatTo(dateTime, appendable);
                generator.writeRawUTF8String(appendable.toByteArray(), 0, appendable.length());
            }
            case OffsetDateTime dateTime -> {
                var appendable = new AsciiByteArrayAppendable(35);
                DATE_TIME.formatTo(dateTime, appendable);
                generator.writeRawUTF8String(appendable.toByteArray(), 0, appendable.length());
            }
            default -> generator.writeString(value.toString());
        }
    }

    default Keyword type() {
        return TYPE;
    }

    Date toDate();
}
