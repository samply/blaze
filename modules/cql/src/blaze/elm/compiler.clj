(ns blaze.elm.compiler
  "Parses ELM expressions into forms and compiles forms into expressions
  defined by the `Expression` protocol of `blaze.elm.compiler.core`.

  Section numbers are according to
  https://cql.hl7.org/04-logicalspecification.html.

  Regarding time zones:
    We use date and time values with and without time zone information here.
    Every local (without time zone) date or time is meant relative to the time
    zone of the :now timestamp in the evaluation context."
  (:refer-clojure :exclude [compile])
  (:require
   [blaze.anomaly :as ba]
   [blaze.elm.boolean]
   [blaze.elm.compiler.aggregate-operators]
   [blaze.elm.compiler.clinical-operators]
   [blaze.elm.compiler.clinical-values]
   [blaze.elm.compiler.comparison-operators]
   [blaze.elm.compiler.conditional-operators]
   [blaze.elm.compiler.core :as core]
   [blaze.elm.compiler.date-time-operators]
   [blaze.elm.compiler.external-data]
   [blaze.elm.compiler.interval-operators]
   [blaze.elm.compiler.list-operators]
   [blaze.elm.compiler.logical-operators]
   [blaze.elm.compiler.nullological-operators]
   [blaze.elm.compiler.parameters]
   [blaze.elm.compiler.queries]
   [blaze.elm.compiler.reusing-logic]
   [blaze.elm.compiler.simple-values]
   [blaze.elm.compiler.string-operators]
   [blaze.elm.compiler.type-operators]
   [blaze.elm.integer]
   [blaze.elm.list]
   [blaze.elm.nil]
   [blaze.elm.spec]
   [blaze.elm.tuple]))

(defn parse
  "Parses the ELM `expression` in `context` into a form.

  The context holds the normalized ELM `:library` and the `:eval-context` of
  the expression definition the expression belongs to. Parsing is pure. It
  resolves the names of the library but does no I/O.

  Returns an anomaly on errors.

  Use `blaze.elm.compiler.library/parse-library` to parse a whole library."
  [context expression]
  (ba/try-anomaly (core/parse* context expression)))

(defn compile
  "Compiles `form` in `context` into an expression.

  The context holds the database `:node`, the `:eval-context` and the
  `:terminology-service` and `:value-set-expander` if `form` holds value sets
  or code systems.

  Returns an anomaly on errors.

  Use `blaze.elm.compiler.library/compile-library` to compile a whole library."
  [context form]
  (ba/try-anomaly (core/compile* context form)))

(defn attach-cache
  "Attaches expression `cache` to `expression` returning a tuple of expression
  that uses `cache` in order to improve evaluation performance and list of
  attached Bloom filters.

  Otherwise the semantics of the returned expression have to be the same as that
  of `expression`."
  [expression cache]
  ((first (core/-attach-cache expression cache))))

(defn resolve-refs
  "Resolves expressions defined in `expression-defs` in `expression`."
  [expression expression-defs]
  (core/-resolve-refs expression expression-defs))

(defn optimize
  "Carries out various optimizations on `expression` using `db`."
  [expression db]
  (core/-optimize expression db))

(defn form
  "Returns the form of `expression`."
  [expression]
  (core/-form expression))

(defn display-form
  "Returns the form of `expression` for display in logs."
  [expression]
  (core/display-form expression))
