package blaze.fhir.spec.type.system;

import clojure.lang.Keyword;
import clojure.lang.RT;
import com.fasterxml.jackson.core.JsonGenerator;

import java.io.IOException;
import java.time.DateTimeException;
import java.time.temporal.Temporal;
import java.time.temporal.ValueRange;

import static blaze.fhir.spec.type.system.Parsing.checkSeparator;
import static blaze.fhir.spec.type.system.Parsing.parseDigits;
import static java.util.Objects.requireNonNull;

public interface Date extends JavaSystemType, Temporal {

    byte HASH_MARKER = 5;

    Keyword TYPE = RT.keyword("system", "date");

    String NAME = "Date";

    ValueRange YEAR_RANGE = ValueRange.of(1, 9999);

    default Keyword type() {
        return TYPE;
    }

    DateTime toDateTime();

    void writeTo(JsonGenerator generator) throws IOException;

    /**
     * Obtains an instance of {@code DateYear}, {@code DateYearMonth} or
     * {@code DateDate} from a text string such as {@code 2007},
     * {@code 2007-12} or {@code 2007-12-03}.
     * <p>
     * All components have to consist of ASCII digits only, the separators
     * have to be at their expected positions and the year has to be in the
     * range 1 to 9999.
     *
     * @param s the text to parse such as "2007-12-03", not null
     * @return the parsed date, not null
     * @throws DateTimeException if the text cannot be parsed
     */
    static Date parse(String s) {
        requireNonNull(s);
        int length = s.length();
        if (length != 4 && length != 7 && length != 10) {
            throw new DateTimeException(String.format("Can't parse `%s` as System.Date because it doesn't has the right length.", s));
        }

        int year = parseDigits(s, 0, 4, NAME);
        if (length == 4) {
            return DateYear.of(year);
        }

        checkSeparator(s, 4, '-', NAME);
        int month = parseDigits(s, 5, 7, NAME);
        if (length == 7) {
            return DateYearMonth.of(year, month);
        }

        checkSeparator(s, 7, '-', NAME);
        return DateDate.of(year, month, parseDigits(s, 8, 10, NAME));
    }
}
