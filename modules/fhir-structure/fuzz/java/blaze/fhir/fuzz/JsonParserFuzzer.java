package blaze.fhir.fuzz;

import clojure.java.api.Clojure;
import clojure.lang.IFn;
import com.code_intelligence.jazzer.api.FuzzedDataProvider;

/**
 * Coverage-guided fuzzing of the FHIR JSON parser with Jazzer.
 * <p>
 * The input is parsed as a resource the way data from clients is parsed. An
 * accepted resource is also written and read back as JSON and as CBOR, the way
 * the resource store does. See the namespace {@code blaze.fhir.fuzz} for the
 * checks.
 * <p>
 * Run with {@code make -C modules/fhir-structure fuzz-json}.
 */
public final class JsonParserFuzzer {

    private static IFn target;

    public static void fuzzerInitialize() {
        Clojure.var("clojure.core", "require").invoke(Clojure.read("blaze.fhir.fuzz"));
        target = (IFn) Clojure.var("blaze.fhir.fuzz", "json-target").invoke();
    }

    public static void fuzzerTestOneInput(FuzzedDataProvider data) {
        target.invoke(data.consumeRemainingAsBytes());
    }
}
