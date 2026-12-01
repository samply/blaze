package blaze.fhir.fuzz;

import clojure.java.api.Clojure;
import clojure.lang.IFn;
import com.code_intelligence.jazzer.api.FuzzedDataProvider;

import java.util.List;

/**
 * Coverage-guided fuzzing of the FHIR CBOR parser with Jazzer.
 * <p>
 * The input is parsed the way resources from the resource store are parsed:
 * the last two bytes select the summary variant and the resource type, the
 * remaining bytes are the CBOR document. See the namespace
 * {@code blaze.fhir.fuzz} for the checks.
 * <p>
 * Run with {@code make -C modules/fhir-structure fuzz-cbor}.
 */
public final class CborParserFuzzer {

    private static IFn target;
    private static List<String> types;

    @SuppressWarnings("unchecked")
    public static void fuzzerInitialize() {
        Clojure.var("clojure.core", "require").invoke(Clojure.read("blaze.fhir.fuzz"));
        target = (IFn) Clojure.var("blaze.fhir.fuzz", "cbor-target").invoke();
        types = (List<String>) Clojure.var("blaze.fhir.fuzz", "resource-types").invoke();
    }

    public static void fuzzerTestOneInput(FuzzedDataProvider data) {
        boolean summary = data.consumeBoolean();
        String type = data.pickValue(types);
        target.invoke(type, summary, data.consumeRemainingAsBytes());
    }
}
