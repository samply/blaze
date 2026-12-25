(ns blaze.db.impl.search-param.near
  (:require
   [blaze.anomaly :as ba :refer [when-ok]]
   [blaze.coll.core :as coll]
   [blaze.db.api :as d]
   [blaze.db.impl.cursor :as cursor]
   [blaze.db.impl.index.index-handle :as ih]
   [blaze.db.impl.index.resource-as-of :as rao]
   [blaze.db.impl.protocols :as p]
   [blaze.db.impl.search-param.near.geo :as spng]
   [blaze.db.impl.search-param.special :as special]
   [blaze.db.impl.search-param.util :as u]
   [blaze.fhir.spec.type :as type]
   [blaze.fhir.spec.type.system :as system]
   [clojure.string :as str]
   [cognitect.anomalies :as anom])
  (:import
   [java.math RoundingMode]))

(set! *warn-on-reflection* true)

(def ^:private ^:const ^long max-coordinate-scale
  "The number of decimal places of coordinates, which is about one millimeter."
  8)

(def ^:private ^:const ^long max-coordinate-integral-digits
  3)

(defn- constrain-coordinate
  "Rounds `coordinate` to `max-coordinate-scale` decimal places.

  Returns nil if `coordinate` has more than `max-coordinate-integral-digits`
  integral digits, because it can't be a geographic coordinate.

  Constrained coordinates have only a few digits, while the exact difference of
  decimals has as many digits as their exponents are apart, which can be
  billions. Rounding has the same problem, so coordinates that round to zero
  because of their exponent are replaced instead of rounded."
  [^BigDecimal coordinate]
  (let [integral-digits (- (.precision coordinate) (.scale coordinate))]
    (cond
      (or (zero? (.signum coordinate))
          (< integral-digits (- max-coordinate-scale)))
      0M

      (< max-coordinate-integral-digits integral-digits)
      nil

      (< max-coordinate-scale (.scale coordinate))
      (.setScale coordinate max-coordinate-scale RoundingMode/HALF_UP)

      :else
      coordinate)))

(defn- position->coords [{:keys [longitude latitude]}]
  (let [lat-val (some-> (:value latitude) constrain-coordinate)
        lon-val (some-> (:value longitude) constrain-coordinate)]
    (when (and lat-val lon-val)
      {:latitude lat-val
       :longitude lon-val})))

(defn- near? [position {:keys [distance] :as compiled-value}]
  (when-let [coordinates (position->coords position)]
    (let [actual-dist (spng/haversine-distance coordinates compiled-value)]
      (<= actual-dist distance))))

(defn- matches? [db resource-handle compiled-values]
  (let [{:keys [position]} @(d/pull db resource-handle)]
    (some #(near? position %) compiled-values)))

(defn- missing-param-msg [arg]
  (format "Missing argument `%s`." arg))

(defn- parsing-err-msg [arg]
  (format "Error parsing argument `%s`." arg))

(defn- update-msg [msg]
  (fn [anomaly]
    (update anomaly ::anom/message #(str msg " " %))))

(defn- parse-decimal-arg [coord name]
  (if (str/blank? coord)
    (ba/incorrect (missing-param-msg name))
    (-> (system/parse-decimal coord)
        (ba/exceptionally (update-msg (parsing-err-msg name))))))

(defn- unsupported-unit-msg [unit]
  (format "Unsupported unit `%s`. Supported are 'km', 'm'." unit))

(defn- parse-distance [dist-str unit]
  (cond
    (str/blank? dist-str)
    1000M

    (or (nil? unit) (= unit "km"))
    (when-ok [dist (parse-decimal-arg dist-str "distance")]
      (* dist 1000))

    (= unit "m")
    (parse-decimal-arg dist-str "distance")

    :else
    (ba/incorrect (unsupported-unit-msg unit))))

(def ^:private ^:const min-latitude -90.0)

(def ^:private ^:const max-latitude 90.0)

(defn invalid-latitude-msg [arg]
  (format
   "Invalid argument `%s` for latitude, must be between %s and %s."
   arg min-latitude max-latitude))

(defn- parse-latitude [val]
  (when-ok [latitude (parse-decimal-arg val "latitude")]
    (if (<= min-latitude latitude max-latitude)
      (constrain-coordinate latitude)
      (ba/incorrect (invalid-latitude-msg val)))))

(def ^:private ^:const min-longitude -180.0M)

(def ^:private ^:const max-longitude 180.0M)

(defn invalid-longitude-msg [val]
  (format
   "Invalid argument `%s` for longitude, must be between %s and %s."
   val min-longitude max-longitude))

(defn- parse-longitude [val]
  (when-ok [longitude (parse-decimal-arg val "longitude")]
    (if (<= min-longitude longitude max-longitude)
      (constrain-coordinate longitude)
      (ba/incorrect (invalid-longitude-msg val)))))

(defn- min-distance [{:keys [position]} compiled-values]
  (when-let [coords (position->coords position)]
    (->> compiled-values
         (map #(spng/haversine-distance coords %))
         (apply min))))

(defn- distance-extension [distance]
  (type/extension
   {:url "http://hl7.org/fhir/StructureDefinition/location-distance"
    :value (type/distance {:value (type/decimal distance)
                           :unit #fhir/string "m"
                           :system #fhir/uri "http://unitsofmeasure.org"
                           :code #fhir/code "m"})}))

(defn- index-handles
  "Returns a reducible collection of index handles of all resources of type
  `tid` near `compiled-value`, starting with `start-id` (optional)."
  ([search-param db tid modifier compiled-value]
   (coll/eduction
    (comp (p/-matcher search-param db modifier [compiled-value])
          (map ih/from-resource-handle))
    (p/-type-list db tid)))
  ([search-param db tid modifier compiled-value start-id]
   (coll/eduction
    (comp (p/-matcher search-param db modifier [compiled-value])
          (map ih/from-resource-handle))
    (p/-type-list db tid start-id))))

(defrecord SearchParamNear [name type code]
  p/SearchParam
  (-validate-modifier [_ modifier]
    (some->> modifier (u/unknown-modifier-anom code)))

  (-compile-value [_ _ value]
    (let [[lat long dist unit] (str/split value #"\|" 4)]
      (when-ok [parsed-lat (parse-latitude lat)
                parsed-long (parse-longitude long)
                parsed-dist (parse-distance dist unit)]
        {:latitude parsed-lat
         :longitude parsed-long
         :distance parsed-dist})))

  (-compile-values [search-param modifier values]
    (u/compile-distinct-values search-param modifier values))

  (-estimated-scan-size [_ db tid _ _]
    (rao/estimated-scan-size (:kv-store db) tid))

  (-supports-ordered-index-handles [_ _ _ _ _]
    true)

  (-ordered-index-handles [search-param db tid modifier compiled-values]
    (cursor/type-list-coll
     db tid (p/-matcher search-param db modifier compiled-values)))

  (-ordered-index-handles [search-param db tid modifier compiled-values start-id]
    (cursor/type-list-coll
     db tid (p/-matcher search-param db modifier compiled-values) start-id))

  (-index-handles [search-param db tid modifier compiled-values]
    (u/per-value-index-handles
     (partial index-handles search-param db tid modifier) compiled-values))

  (-index-handles [search-param db tid modifier compiled-values start-id]
    (u/per-value-index-handles
     db tid (partial index-handles search-param db tid modifier)
     compiled-values start-id))

  (-supports-ordered-compartment-index-handles [_ _ _]
    false)

  (-ordered-compartment-index-handles [_ _ _ _ _ _]
    (ba/unsupported))

  (-ordered-compartment-index-handles [_ _ _ _ _ _ _]
    (ba/unsupported))

  (-matcher [_ db _ compiled-values]
    (filter #(matches? db % compiled-values)))

  (-single-version-id-matcher [search-param db tid modifier compiled-values]
    (u/single-version-id-matcher search-param db tid modifier compiled-values))

  (-postprocess-matches [_ _ _ _ _])

  (-index-values [_ _ _]
    [])

  p/MatchExtension
  (-match-extension-fn [_ _ compiled-values]
    (fn [resource]
      (some-> (min-distance resource compiled-values) distance-extension))))

(defmethod special/special-search-param "near"
  [_ _]
  (->SearchParamNear "near" "special" "near"))
