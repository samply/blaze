(ns blaze.terminology-service.local.value-set.vcl.parser
  "Parser for the ValueSet Compose Language (VCL).

  A recursive descent parser. Each parse function takes the parser state and
  returns either the new state, a tuple of a parsed value and the new state or
  an anomaly. The state is a map of:

   * :tokens  - the remaining tokens, where the last one is always of type :eof
   * :include - the components of ValueSet.compose.include parsed so far
   * :exclude - the components of ValueSet.compose.exclude parsed so far

  See: https://build.fhir.org/ig/FHIR/ig-guidance/vcl.html"
  (:require
   [blaze.anomaly :as ba :refer [when-ok]]
   [blaze.fhir.spec.type :as type]
   [clojure.string :as str])
  (:import
   [java.util.regex Matcher]))

(set! *warn-on-reflection* true)

(def ^:private symbol-types
  {"-" :dash
   "(" :open
   ")" :close
   "{" :lcrly
   "}" :rcrly
   ";" :semi
   "," :comma
   "." :dot
   "*" :star
   "=" :eq
   "<<" :is-a
   "~<<" :is-not-a
   "<" :desc-of
   "/" :regex
   "^" :in
   "~^" :not-in
   ">>" :generalizes
   "<!" :child-of
   "!!<" :desc-leaf
   "?" :exists})

(def ^:private filter-ops
  "Map of the token types that are filter operators to FHIR filter operators."
  {:eq "="
   :is-a "is-a"
   :is-not-a "is-not-a"
   :desc-of "descendent-of"
   :regex "regex"
   :in "in"
   :not-in "not-in"
   :generalizes "generalizes"
   :child-of "child-of"
   :desc-leaf "descendent-leaf"
   :exists "exists"})

(def ^:private token-pattern
  "Matches a single token with one group for each of symbol, quoted value, URI
  and simple code. None of the groups matches in case of whitespace."
  (re-pattern
   (str "\\p{javaWhitespace}++"
        "|(~<<|!!<|<<|<!|>>|~\\^|[-(){};,.*=/^<?])"
        "|\"((?:[^\"\\\\]|\\\\[\\s\\S])*+)\""
        "|(\\p{L}[\\p{L}\\p{Nd}_-]*+:[\\p{L}\\p{Nd}?&%+.@#$!{}_/-]*+(?:\\|[^()\\p{javaWhitespace}]*+)?)"
        "|([\\p{L}\\p{Nd}][\\p{L}\\p{Nd}_-]*+)")))

(defn- error [message {:keys [position]}]
  (ba/incorrect (format "%s at position %d" message position)))

(defn- unescape [s]
  (str/replace s #"\\([\"\\])" "$1"))

(defn- match->token [^Matcher matcher position]
  (let [token (fn [type value] {:type type :value value :position position})]
    (condp #(.group ^Matcher %2 (int %1)) matcher
      1 :>> #(token (symbol-types %) %)
      2 :>> #(token :quoted-value (unescape %))
      3 :>> #(token :uri %)
      4 :>> #(token :scode %)
      nil)))

(defn- lex-error [s position]
  (let [char (nth s position)]
    (error (if (= \" char)
             "Unterminated quoted string"
             (str "Unexpected character: " char))
           {:position position})))

(defn- tokenize
  "Returns a vector of the tokens of `s`, ending with a token of type :eof, or
  an anomaly if `s` contains something that isn't a token."
  [s]
  (let [matcher (re-matcher token-pattern s)]
    (loop [tokens []]
      (let [position (.regionStart matcher)]
        (cond
          (= (count s) position)
          (conj tokens {:type :eof :value "" :position position})

          (.lookingAt matcher)
          (let [token (match->token matcher position)]
            (.region matcher (.end matcher) (count s))
            (recur (cond-> tokens token (conj token))))

          :else (lex-error s position))))))

(defn- current [{[token] :tokens}]
  token)

(defn- current-type [state]
  (:type (current state)))

(defn- next-type [{[_ token] :tokens}]
  (:type token))

(defn- at-code? [state]
  (#{:scode :quoted-value} (current-type state)))

(defn- advance [state]
  (update state :tokens rest))

(defn- type-name [type]
  (str/replace (str/upper-case (name type)) "-" "_"))

(defn- expect [state type]
  (if (= type (current-type state))
    state
    (error (format "Expected %s but got %s" (type-name type)
                   (type-name (current-type state)))
           (current state))))

(defn- consume [state type]
  (when-ok [state (expect state type)]
    (advance state)))

(defn- start-component
  "Appends a new component with optional `system` to the components of `clause`
  which is either :include or :exclude."
  [state clause system]
  (update state clause (fnil conj [])
          (cond-> {:fhir/type :fhir.ValueSet.compose/include}
            system (assoc :system (type/uri system)))))

(defn- last-component-path [state clause]
  [clause (dec (count (clause state)))])

(defn- append [state path key x]
  (update-in state (conj path key) (fnil conj []) x))

(defn- append-concept [state path code]
  (append state path :concept
          {:fhir/type :fhir.ValueSet.compose.include/concept
           :code (type/code code)}))

(defn- append-filter [state path property op value]
  (append state path :filter
          {:fhir/type :fhir.ValueSet.compose.include/filter
           :property (type/code property)
           :op (type/code op)
           :value (type/string value)}))

(defn- append-all-codes-filter [state path]
  (append-filter state path "concept" "exists" "true"))

(defn- encode-expr [expr]
  (str/escape expr {\% "%25" \& "%26" \( "%28" \) "%29" \= "%3D" \? "%3F" \# "%23"}))

(defn- implicit-value-set-url [system filter-list]
  (str "http://fhir.org/VCL?v1="
       (encode-expr (str (when system (str "(" system ")")) "(" filter-list ")"))))

(defn- parse-code [state]
  (if (at-code? state)
    [(:value (current state)) (advance state)]
    (error "Expected code" (current state))))

(defn- parse-quoted-string [state]
  (if (= :quoted-value (current-type state))
    [(:value (current state)) (advance state)]
    (error "Expected quoted string" (current state))))

(defn- parse-more-codes
  "Parses zero or more codes, each preceded by a comma, and returns them appended
  to `codes`, separated by commas."
  [state codes]
  (if (= :comma (current-type state))
    (when-ok [[code state] (parse-code (advance state))]
      (recur state (str codes "," code)))
    [codes state]))

(defn- parse-filter-list
  "Returns everything up to the curly brace closing the filter list as string."
  [state]
  (loop [state state depth 0 values []]
    (let [{:keys [type value]} (current state)]
      (cond
        (= :eof type) (expect state :rcrly)
        (and (= :rcrly type) (zero? depth)) [(str/join values) state]
        :else (recur (advance state)
                     (case type :lcrly (inc depth) :rcrly (dec depth) depth)
                     (conj values value))))))

(defn- parse-code-list-value
  "Parses codes up to and including the closing curly brace and returns them
  separated by commas."
  [state]
  (when-ok [[code state] (parse-code state)
            [codes state] (parse-more-codes state code)
            state (consume state :rcrly)]
    [codes state]))

(defn- parse-implicit-value-set
  "Parses a filter list up to and including the closing curly brace and returns
  the URL of the implicit value set it defines on `system`."
  [state system]
  (when-ok [[filter-list state] (parse-filter-list state)]
    [(implicit-value-set-url system filter-list) (advance state)]))

(defn- parse-braced-filter-value [state system]
  (when-ok [[_ after-code] (parse-code state)]
    (if (contains? filter-ops (current-type after-code))
      (parse-implicit-value-set state system)
      (parse-code-list-value state))))

(defn- parse-in-value [state system]
  (case (current-type state)
    :lcrly (parse-braced-filter-value (advance state) system)
    :uri [(:value (current state)) (advance state)]
    (parse-code state)))

(defn- parse-filter
  "Parses the operator and value of a filter on `property`."
  [state path property]
  (let [op (current-type state)
        state (advance state)]
    (when-ok [[value state]
              (case op
                :regex (parse-quoted-string state)
                (:in :not-in) (parse-in-value state (:value (:system (get-in state path))))
                (parse-code state))]
      (append-filter state path property (filter-ops op) value))))

(defn- parse-code-or-filter [state path]
  (when-ok [[code state] (parse-code state)]
    (if (contains? filter-ops (current-type state))
      (parse-filter state path code)
      (append-concept state path code))))

(defn- parse-braced-of-value [state system]
  (if (= :comma (next-type state))
    (parse-code-list-value state)
    (parse-implicit-value-set state system)))

(defn- parse-of-value [state system]
  (case (current-type state)
    :lcrly (parse-braced-of-value (advance state) system)
    (:star :uri :scode :quoted-value) [(:value (current state)) (advance state)]
    (error "Expected code, codeList, STAR, URI or filterList" (current state))))

(defn- parse-of
  "Parses a value followed by a dot and a property."
  [state path system]
  (when-ok [[value state] (parse-of-value state system)
            state (consume state :dot)
            [property state] (parse-code state)]
    (append-filter state path property "=" value)))

(defn- parse-value-set-uri [state]
  (case (current-type state)
    :uri [(:value (current state)) (advance state)]
    :open (let [state (advance state)
                uri (:value (current state))]
            (when-ok [state (consume state :uri)
                      state (consume state :close)]
              [uri state]))
    (error "Expected URI after ^" (current state))))

(defn- parse-include-value-set [state path]
  (when-ok [[uri state] (parse-value-set-uri (advance state))]
    (append state path :valueSet (type/canonical uri))))

(defn- parse-simple-expr [state clause system]
  (let [state (start-component state clause system)
        path (last-component-path state clause)]
    (cond
      (= :dot (next-type state)) (parse-of state path system)
      (= :star (current-type state)) (append-all-codes-filter (advance state) path)
      (at-code? state) (parse-code-or-filter state path)
      (= :in (current-type state)) (parse-include-value-set state path)
      :else (parse-of state path system))))

(defn- parse-code-list-item [state path]
  (if (= :star (current-type state))
    (append-all-codes-filter (advance state) path)
    (when-ok [[code state] (parse-code state)]
      (append-concept state path code))))

(defn- parse-code-list
  "Parses a list of codes into a single component."
  [state clause system]
  (let [state (start-component state clause system)
        path (last-component-path state clause)]
    (loop [state (parse-code-list-item state path)]
      (when-ok [state state]
        (if (#{:semi :comma} (current-type state))
          (recur (parse-code-list-item (advance state) path))
          state)))))

(defn- code-list?
  "Returns true if there is neither a nested expression nor an operator up to the
  next closing parenthesis."
  {:arglists '([state])}
  [{:keys [tokens]}]
  (not-any? #(or (#{:open :dash} %) (contains? filter-ops %))
            (take-while (complement #{:close}) (map :type tokens))))

(defn- parse-optional-system [state]
  (if (and (= :open (current-type state)) (= :uri (next-type state)))
    (let [state (advance state)]
      (when-ok [after-system (consume (advance state) :close)]
        [(:value (current state)) after-system]))
    [nil state]))

(declare parse-sub-expr)

(defn- parse-conjunction [state clause]
  (let [path (last-component-path state clause)]
    (loop [state state]
      (when-ok [state state]
        (if (= :comma (current-type state))
          (let [state (advance state)]
            (recur (if (at-code? state)
                     (parse-code-or-filter state path)
                     (parse-sub-expr state clause))))
          state)))))

(defn- parse-disjunction [state clause]
  (loop [state state]
    (when-ok [state state]
      (if (= :semi (current-type state))
        (recur (parse-sub-expr (advance state) clause))
        state))))

(defn- parse-operation
  "Parses the conjunction, disjunction or exclusion following a sub expression.
  Returns nil if there is none."
  [state clause]
  (case (current-type state)
    :comma (parse-conjunction state clause)
    :semi (parse-disjunction state clause)
    :dash (parse-sub-expr (advance state) :exclude)
    nil))

(defn- parse-nested-expr [state clause]
  (loop [state (parse-sub-expr state clause)]
    (when-ok [state state]
      (if-let [state (parse-operation state clause)]
        (recur state)
        state))))

(defn- parse-sub-expr [state clause]
  (when-ok [[system state] (parse-optional-system state)]
    (if (= :open (current-type state))
      (when-ok [[inner-system state] (parse-optional-system (advance state))
                state (if (code-list? state)
                        (parse-code-list state clause (or inner-system system))
                        (parse-nested-expr state clause))]
        (consume state :close))
      (parse-simple-expr state clause system))))

(defn- parse-expr [state]
  (when-ok [state (parse-sub-expr state :include)
            state (or (parse-operation state :include) state)]
    (expect state :eof)))

(defn- value-set
  {:arglists '([state])}
  [{:keys [include exclude]}]
  {:fhir/type :fhir/ValueSet
   :compose
   (cond-> {:fhir/type :fhir.ValueSet/compose :include include}
     exclude (assoc :exclude exclude))})

(defn parse
  "Parses the VCL expression `expr` and returns a ValueSet resource with the
  corresponding compose or an anomaly if `expr` is invalid.

  Positions in messages are zero-based and relative to the trimmed expression."
  [expr]
  (if (str/blank? expr)
    (ba/incorrect "VCL expression cannot be empty")
    (when-ok [tokens (tokenize (str/trim expr))
              state (parse-expr {:tokens tokens})]
      (value-set state))))
