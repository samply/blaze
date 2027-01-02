(ns blaze.job.parameter.spec
  (:require
   [blaze.job.parameter :as-alias parameter]
   [blaze.job.parameter.unit :as-alias unit]
   [clojure.set :as set]
   [clojure.spec.alpha :as s]
   [clojure.string :as str]))

(defn- only-keys [& keys]
  (fn [m] (set/subset? (set (clojure.core/keys m)) (set keys))))

(s/def ::parameter/non-blank-string
  (s/and string? (complement str/blank?)))

(s/def ::parameter/id
  ::parameter/non-blank-string)

(s/def ::parameter/name
  ::parameter/non-blank-string)

(s/def ::parameter/code
  (s/and string? #(re-matches #"[a-z]+(-[a-z]+)*" %)))

(s/def ::parameter/type
  #{:code :canonical :decimal :positiveInt})

(s/def ::parameter/required
  boolean?)

(s/def ::parameter/value-set
  ::parameter/non-blank-string)

(s/def ::parameter/codes
  (s/coll-of string? :kind vector? :min-count 1))

(s/def ::unit/code
  ::parameter/non-blank-string)

(s/def ::unit/display
  ::parameter/non-blank-string)

(s/def ::parameter/unit
  (s/and (s/keys :req-un [::unit/code ::unit/display])
         (only-keys :code :display)))

(s/def ::parameter/min
  number?)

(s/def ::parameter/max
  number?)

(s/def ::parameter/default
  some?)

(s/def ::parameter/short
  ::parameter/non-blank-string)

(s/def ::parameter/definition
  ::parameter/non-blank-string)

(defn- value-set-iff-code? [{:keys [type value-set]}]
  (= (= :code type) (some? value-set)))

(defn- unit-only-for-decimal? [{:keys [type unit]}]
  (or (nil? unit) (= :decimal type)))

(s/def ::parameter/parameter
  (s/and (s/keys :req-un [::parameter/code ::parameter/type ::parameter/short
                          ::parameter/definition]
                 :opt-un [::parameter/required ::parameter/value-set
                          ::parameter/codes ::parameter/unit ::parameter/min
                          ::parameter/max ::parameter/default])
         (only-keys :code :type :short :definition :required :value-set :codes
                    :unit :min :max :default)
         value-set-iff-code?
         unit-only-for-decimal?))

(s/def ::parameter/parameters
  (s/coll-of ::parameter/parameter :kind vector? :min-count 1))

(s/def ::parameter/description
  (s/and (s/keys :req-un [::parameter/id ::parameter/name ::parameter/parameters])
         (only-keys :id :name :parameters)))

(s/def ::parameter/params
  (s/map-of simple-keyword? some?))
