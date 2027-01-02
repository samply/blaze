(ns blaze.job.disk-perf-test
  (:require
   [blaze.anomaly :as ba]
   [blaze.async.comp :as ac]
   [blaze.db.api :as d]
   [blaze.db.api-spec]
   [blaze.db.kv :as kv]
   [blaze.db.kv.mem]
   [blaze.db.kv.spec]
   [blaze.db.node :as node]
   [blaze.db.resource-store :as rs]
   [blaze.db.resource-store.kv :as rs-kv]
   [blaze.db.search-param-registry]
   [blaze.db.search-param-registry-spec]
   [blaze.db.tx-cache]
   [blaze.db.tx-log :as tx-log]
   [blaze.db.tx-log.local]
   [blaze.fhir.canonical :as canonical]
   [blaze.fhir.parsing-context]
   [blaze.fhir.test-util :refer [structure-definition-repo]]
   [blaze.fhir.writing-context]
   [blaze.job-scheduler :as js]
   [blaze.job.disk-perf :as job-disk-perf]
   [blaze.job.disk-perf-spec]
   [blaze.job.disk-perf.engine :as engine]
   [blaze.job.disk-perf.parameter :as disk-perf-parameter]
   [blaze.job.parameter :as parameter]
   [blaze.job.parameter.spec]
   [blaze.job.test-util :as jtu]
   [blaze.job.util :as job-util]
   [blaze.module.test-util :refer [given-failed-system with-system]]
   [blaze.test-util :as tu :refer [with-global-log-capture]]
   [blaze.time :as bt]
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as st]
   [clojure.test :as test :refer [are deftest is testing]]
   [cognitect.anomalies :as anom]
   [integrant.core :as ig]
   [java-time.api :as time]
   [juxt.iota :refer [given]])
  (:import
   [java.nio.file Files]
   [java.nio.file.attribute FileAttribute]
   [java.util.concurrent TimeUnit]))

(set! *warn-on-reflection* true)
(st/instrument)

(test/use-fixtures :each tu/fixture)

(defn- new-tmp-dir! []
  (str (Files/createTempDirectory "blaze-disk-perf-job-test" (make-array FileAttribute 0))))

(defn- config [dir]
  {:blaze/job-scheduler
   {:node (ig/ref :blaze.db.admin/node)
    :handlers {:blaze.job/disk-perf (ig/ref :blaze.job/disk-perf)}
    :clock (ig/ref :blaze.test/offset-clock)
    :rng-fn (ig/ref :blaze.test/fixed-rng-fn)}

   :blaze.job/disk-perf
   {:dirs {"index" dir}
    :admin-node (ig/ref :blaze.db.admin/node)
    :executor (ig/ref :blaze.job.disk-perf/executor)
    :block-size 16384
    :clock (ig/ref :blaze.test/offset-clock)}

   :blaze.job.disk-perf/executor {}

   :blaze.db.admin/node
   {:tx-log (ig/ref :blaze.db.admin/tx-log)
    :tx-cache (ig/ref :blaze.db.admin/tx-cache)
    :resource-cache (ig/ref :blaze.db/resource-cache)
    :resource-store (ig/ref :blaze.db/resource-store)
    :kv-store (ig/ref :blaze.db.admin/index-kv-store)
    :resource-indexer (ig/ref :blaze.db.node.admin/resource-indexer)
    :search-param-registry (ig/ref :blaze.db/search-param-registry)
    :scheduler (ig/ref :blaze/scheduler)
    :poll-timeout (time/millis 10)}

   :blaze.db/resource-cache
   {:resource-store (ig/ref :blaze.db/resource-store)}

   [::tx-log/local :blaze.db.admin/tx-log]
   {:kv-store (ig/ref :blaze.db.admin/transaction-kv-store)
    :clock (ig/ref :blaze.test/fixed-clock)}

   [::kv/mem :blaze.db.admin/transaction-kv-store]
   {:column-families {}}

   [:blaze.db/tx-cache :blaze.db.admin/tx-cache]
   {:kv-store (ig/ref :blaze.db.admin/index-kv-store)}

   [::kv/mem :blaze.db.admin/index-kv-store]
   {:column-families
    {:search-param-value-index nil
     :resource-value-index nil
     :compartment-search-param-value-index nil
     :compartment-resource-type-index nil
     :active-search-params nil
     :tx-success-index {:reverse-comparator? true}
     :tx-error-index nil
     :t-by-instant-index {:reverse-comparator? true}
     :resource-as-of-index nil
     :type-as-of-index nil
     :system-as-of-index nil
     :type-stats-index nil
     :system-stats-index nil}}

   [::node/resource-indexer :blaze.db.node.admin/resource-indexer]
   {:kv-store (ig/ref :blaze.db.admin/index-kv-store)
    :resource-store (ig/ref :blaze.db/resource-store)
    :search-param-registry (ig/ref :blaze.db/search-param-registry)
    :executor (ig/ref :blaze.db.node.resource-indexer.admin/executor)}

   [:blaze.db.node.resource-indexer/executor :blaze.db.node.resource-indexer.admin/executor]
   {}

   ::rs/kv
   {:kv-store (ig/ref :blaze.db/resource-kv-store)
    :parsing-context (ig/ref :blaze.fhir.parsing-context/resource-store)
    :writing-context (ig/ref :blaze.fhir/writing-context)
    :executor (ig/ref ::rs-kv/executor)}

   [::kv/mem :blaze.db/resource-kv-store]
   {:column-families {}}

   ::rs-kv/executor {}

   :blaze.db/search-param-registry
   {:structure-definition-repo structure-definition-repo}

   [:blaze.fhir/parsing-context :blaze.fhir.parsing-context/resource-store]
   {:structure-definition-repo structure-definition-repo
    :fail-on-unknown-property false
    :include-summary-only true
    :mode :internal}

   :blaze.fhir/writing-context
   {:structure-definition-repo structure-definition-repo}

   :blaze/scheduler {}

   :blaze.test/fixed-clock {}

   :blaze.test/offset-clock
   {:clock (ig/ref :blaze.test/fixed-clock)
    :offset-seconds 11}

   :blaze.test/fixed-rng-fn {}})

(deftest init-test
  (testing "nil config"
    (given-failed-system {:blaze.job/disk-perf nil}
      :key := :blaze.job/disk-perf
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `map?))

  (testing "missing config"
    (given-failed-system {:blaze.job/disk-perf {}}
      :key := :blaze.job/disk-perf
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% :dirs))
      [:cause-data ::s/problems 1 :pred] := `(fn ~'[%] (contains? ~'% :admin-node))
      [:cause-data ::s/problems 2 :pred] := `(fn ~'[%] (contains? ~'% :executor))
      [:cause-data ::s/problems 3 :pred] := `(fn ~'[%] (contains? ~'% :block-size))
      [:cause-data ::s/problems 4 :pred] := `(fn ~'[%] (contains? ~'% :clock))))

  (doseq [key [:admin-node :executor :block-size :clock]]
    (testing (str "missing " (name key))
      (given-failed-system (update (config (new-tmp-dir!)) :blaze.job/disk-perf dissoc key)
        :key := :blaze.job/disk-perf
        :reason := ::ig/build-failed-spec
        [:cause-data ::s/problems 0 :pred] := `(fn ~'[%] (contains? ~'% ~key)))))

  (testing "invalid dirs"
    (given-failed-system (assoc-in (config (new-tmp-dir!)) [:blaze.job/disk-perf :dirs] ::invalid)
      :key := :blaze.job/disk-perf
      :reason := ::ig/build-failed-spec
      [:cause-data ::s/problems 0 :via] := [:blaze.job.disk-perf/dirs]
      [:cause-data ::s/problems 0 :val] := ::invalid)))

(derive :blaze.db.admin/node :blaze.db/node)

(def ^:private tiny-params
  "Parameters resulting in a benchmark run of well under a second."
  {:file-size 0.00390625M
   :phase-duration 0.2M
   :max-concurrency 2})

(deftest job-test
  (testing "with all parameters"
    (let [job (job-disk-perf/job (bt/offset-date-time)
                                 {:database "index"
                                  :file-size 4M
                                  :phase-duration 30M
                                  :max-concurrency 8})]
      (testing "meta.profile carries only the current canonical"
        (given (:profile (:meta job))
          count := 1
          [0] := #fhir/canonical "https://blaze-server.org/fhir/StructureDefinition/DiskPerfJob"))

      (testing "code carries both JobType systems with display, current first"
        (given (:coding (:code job))
          count := 2
          [0 :system] := #fhir/uri "https://blaze-server.org/fhir/CodeSystem/JobType"
          [0 :code] := #fhir/code "disk-perf"
          [0 :display] := #fhir/string "Measure Disk Performance"
          [1 :system] := #fhir/uri "https://samply.github.io/blaze/fhir/CodeSystem/JobType"
          [1 :code] := #fhir/code "disk-perf"
          [1 :display] := #fhir/string "Measure Disk Performance"))

      (testing "all four inputs are present"
        (given (:input job)
          count := 4
          [0 :value] := #fhir/code "index"
          [1 :value :value :value] := 4M
          [1 :value :code] := #fhir/code "GiBy"
          [2 :value :value :value] := 30M
          [2 :value :code] := #fhir/code "s"
          [3 :value] := #fhir/positiveInt 8))))

  (testing "without parameters"
    (let [job (job-disk-perf/job (bt/offset-date-time) {})]
      (is (nil? (:input job))))))

(deftest params-spec-test
  (testing "the parameter bounds are valid"
    (are [params] (s/valid? ::job-disk-perf/params params)
      {:file-size 0.0009765625M}
      {:database "index"}
      {:database "transaction"}
      {:database "resource"}
      {:file-size 64M}
      {:phase-duration 0.001M}
      {:phase-duration 300M}
      {:max-concurrency 1}
      {:max-concurrency 1024}))

  (testing "out-of-range parameters are invalid"
    (are [params] (not (s/valid? ::job-disk-perf/params params))
      {:database "foo"}
      {:file-size 0.0009M}
      {:file-size 100M}
      {:phase-duration 0M}
      {:phase-duration 0.0009M}
      {:phase-duration 400M}
      {:max-concurrency 0}
      {:max-concurrency 1025})))

(deftest description-test
  (is (s/valid? ::parameter/description disk-perf-parameter/description)))

(deftest params-test
  (testing "reads what job writes"
    (are [params] (= params (job-util/params (job-disk-perf/job (bt/offset-date-time) params)))
      {}
      {:database "index"}
      {:database "transaction" :file-size 4M :phase-duration 30M :max-concurrency 8})))

(defn- output-value [job code]
  (job-util/output-value job (canonical/url "CodeSystem/DiskPerfJobOutput") code))

(def ^:private concurrency-extension-url
  (canonical/url "StructureDefinition/disk-perf-concurrency"))

(defn- outputs [job code]
  (job-util/outputs job (canonical/url "CodeSystem/DiskPerfJobOutput") code))

(deftest simple-job-execution-test
  (testing "success"
    (with-system [{:blaze/keys [job-scheduler] :as system} (config (new-tmp-dir!))]

      @(js/create-job job-scheduler (job-disk-perf/job (bt/offset-date-time) tiny-params))

      (testing "the job is completed"
        (let [job @(jtu/pull-job system :completed)]
          (given job
            :fhir/type := :fhir/Task
            job-util/job-number := "1"
            jtu/combined-status := :completed
            [#(output-value % "score") :value] :? #(and (decimal? %) (<= 0M % 100M))
            [#(output-value % "rating")] :? #{#fhir/code "excellent" #fhir/code "good"
                                              #fhir/code "acceptable" #fhir/code "insufficient"}
            [#(output-value % "seq-write-throughput") :value :value] :? pos?
            [#(output-value % "seq-write-throughput") :code] := #fhir/code "By/s"
            [#(outputs % "read-iops") count] := 2
            [#(outputs % "read-iops") 0 :extension 0 :url] := concurrency-extension-url
            [#(outputs % "read-iops") 0 :extension 0 :value] := #fhir/positiveInt 1
            [#(outputs % "read-iops") 0 :value :value :value] :? pos?
            [#(outputs % "read-iops") 0 :value :code] := #fhir/code "/s"
            [#(outputs % "read-iops") 1 :extension 0 :value] := #fhir/positiveInt 2
            [#(outputs % "read-iops") 1 :value :value :value] :? pos?
            [#(outputs % "read-throughput") count] := 2
            [#(outputs % "read-throughput") 0 :value :value :value] :? pos?
            [#(outputs % "read-latency-p50") count] := 2
            [#(outputs % "read-latency-p50") 0 :extension 0 :value] := #fhir/positiveInt 1
            [#(outputs % "read-latency-p50") 0 :value :value :value] :? pos?
            [#(outputs % "read-latency-p50") 0 :value :code] := #fhir/code "us"
            [#(outputs % "read-latency-p95") count] := 2
            [#(outputs % "read-latency-p99") count] := 2
            [#(outputs % "read-latency-max") count] := 2
            [#(output-value % "fsync-rate") :value :value] :? pos?
            [#(output-value % "fsync-latency-p50") :value :value] :? pos?
            [#(output-value % "fsync-latency-p95") :value :value] :? pos?
            [#(output-value % "fsync-latency-p99") :value :value] :? pos?
            [#(output-value % "direct-io")] :? #(contains? #{#fhir/boolean true #fhir/boolean false} %)
            [#(output-value % "processing-duration") :value :value] :? #(and (decimal? %) (pos? %))
            [#(output-value % "processing-duration") :code] := #fhir/code "s")

          (testing "the phase outputs are removed"
            (is (nil? (output-value job "current-phase")))
            (is (nil? (output-value job "phase-progress"))))

          (testing "the response resource is a Parameters resource with the results"
            (given (job-util/response-resource job)
              :fhir/type := :fhir/Parameters
              [:parameter count] := 11
              [:parameter 0 :name] := #fhir/string "seq-write-throughput"
              [:parameter 0 :value :code] := #fhir/code "By/s"
              [:parameter 0 :value :value :value] :? pos?
              [:parameter 1 :name] := #fhir/string "rand-read"
              [:parameter 1 :part 0 :name] := #fhir/string "concurrency"
              [:parameter 1 :part 0 :value] := #fhir/positiveInt 1
              [:parameter 1 :part 1 :name] := #fhir/string "iops"
              [:parameter 1 :part 1 :value :code] := #fhir/code "/s"
              [:parameter 1 :part 1 :value :value :value] :? pos?
              [:parameter 1 :part 2 :name] := #fhir/string "throughput"
              [:parameter 1 :part 2 :value :code] := #fhir/code "By/s"
              [:parameter 1 :part 3 :name] := #fhir/string "latency-p50"
              [:parameter 1 :part 3 :value :code] := #fhir/code "us"
              [:parameter 1 :part 4 :name] := #fhir/string "latency-p95"
              [:parameter 1 :part 5 :name] := #fhir/string "latency-p99"
              [:parameter 1 :part 6 :name] := #fhir/string "latency-max"
              [:parameter 2 :name] := #fhir/string "rand-read"
              [:parameter 2 :part 0 :name] := #fhir/string "concurrency"
              [:parameter 2 :part 0 :value] := #fhir/positiveInt 2
              [:parameter 2 :part 1 :value :value :value] :? pos?
              [:parameter 3 :name] := #fhir/string "fsync-rate"
              [:parameter 4 :name] := #fhir/string "fsync-latency-p50"
              [:parameter 5 :name] := #fhir/string "fsync-latency-p95"
              [:parameter 6 :name] := #fhir/string "fsync-latency-p99"
              [:parameter 7 :name] := #fhir/string "direct-io"
              [:parameter 8 :name] := #fhir/string "score"
              [:parameter 8 :value :value] :? #(and (decimal? %) (<= 0M % 100M))
              [:parameter 9 :name] := #fhir/string "rating"
              [:parameter 10 :name] := #fhir/string "processing-duration"
              [:parameter 10 :value :code] := #fhir/code "s"))))

      (testing "job history starts with ready and started and ends with completed"
        (let [history @(jtu/pull-job-history system)]
          (given history
            [0 jtu/combined-status] := :ready
            [1 jtu/combined-status] := :in-progress/started)
          (is (= :completed (jtu/combined-status (last history))))))))

  (testing "with default parameters for max concurrency"
    (with-system [{:blaze/keys [job-scheduler] :as system} (config (new-tmp-dir!))]

      @(js/create-job job-scheduler (job-disk-perf/job (bt/offset-date-time)
                                                       (dissoc tiny-params :max-concurrency)))

      (testing "the job is completed with a sweep up to the default of 32"
        (given @(jtu/pull-job system :completed)
          jtu/combined-status := :completed
          [#(outputs % "read-iops") count] := 6
          [#(outputs % "read-iops") 0 :extension 0 :value] := #fhir/positiveInt 1
          [#(outputs % "read-iops") 5 :extension 0 :value] := #fhir/positiveInt 32
          [#(outputs % "read-iops") 5 :value :value :value] :? pos?))))

  (testing "no local storage directory"
    (with-system [{:blaze/keys [job-scheduler] :as system}
                  (assoc-in (config (new-tmp-dir!)) [:blaze.job/disk-perf :dirs] {})]

      @(js/create-job job-scheduler (job-disk-perf/job (bt/offset-date-time) tiny-params))

      (testing "the job has failed"
        (given @(jtu/pull-job system :failed)
          jtu/combined-status := :failed
          job-util/error-msg := "No local storage directory available for the `index` database."))))

  (testing "unknown database"
    (with-system [{:blaze/keys [job-scheduler] :as system} (config (new-tmp-dir!))]

      @(js/create-job job-scheduler (job-disk-perf/job (bt/offset-date-time)
                                                       (assoc tiny-params :database "resource")))

      (testing "the job has failed"
        (given @(jtu/pull-job system :failed)
          jtu/combined-status := :failed
          job-util/error-msg := "No local storage directory available for the `resource` database."))))

  ;; the out-of-range jobs below can't be built via job-disk-perf/job because
  ;; its params spec rejects them, so a valid job is built first and the input
  ;; value replaced afterwards, like a client bypassing validation could
  ;; submit it via the $disk-perf operation
  (testing "invalid file size"
    (with-system [{:blaze/keys [job-scheduler] :as system} (config (new-tmp-dir!))]

      @(js/create-job job-scheduler
                      (-> (job-disk-perf/job (bt/offset-date-time) tiny-params)
                          (assoc-in [:input 0 :value :value] #fhir/decimal 100M)))

      (testing "the job has failed"
        (given @(jtu/pull-job system :failed)
          jtu/combined-status := :failed
          job-util/error-msg := "Invalid value for parameter `file-size`. Should be a decimal between 0.0009765625 and 64 GiBy but was `100`."))))

  (testing "invalid phase duration"
    (with-system [{:blaze/keys [job-scheduler] :as system} (config (new-tmp-dir!))]

      @(js/create-job job-scheduler
                      (-> (job-disk-perf/job (bt/offset-date-time) tiny-params)
                          (assoc-in [:input 1 :value :value] #fhir/decimal 0M)))

      (testing "the job has failed"
        (given @(jtu/pull-job system :failed)
          jtu/combined-status := :failed
          job-util/error-msg := "Invalid value for parameter `phase-duration`. Should be a decimal between 0.001 and 300 s but was `0`."))))

  (testing "invalid max concurrency"
    (with-system [{:blaze/keys [job-scheduler] :as system} (config (new-tmp-dir!))]

      @(js/create-job job-scheduler
                      (-> (job-disk-perf/job (bt/offset-date-time) tiny-params)
                          (assoc-in [:input 2 :value] #fhir/positiveInt 1025)))

      (testing "the job has failed"
        (given @(jtu/pull-job system :failed)
          jtu/combined-status := :failed
          job-util/error-msg := "Invalid value for parameter `max-concurrency`. Should be an integer between 1 and 1024 but was `1025`.")))))

(defn- pull-job-in-phase*
  [{:blaze.db.admin/keys [node] :as system} id phase]
  (-> (d/with-db node #(d/pull node (d/resource-handle % "Task" id)))
      (ac/then-compose-async
       (fn [job]
         (if (= phase (:value (output-value job "current-phase")))
           (ac/completed-future job)
           (pull-job-in-phase* system id phase)))
       (ac/delayed-executor 10 TimeUnit/MILLISECONDS))))

(defn- pull-job-in-phase
  "Waits until the job with `id` is in `phase` or 10 seconds are eclipsed.

  Pausing a job right after the first progress update races the burst of
  progress updates at the start of the benchmark, because pausing doesn't
  retry on concurrent update conflicts. Once the rand-read phase is reached,
  the updates settle to one per 10 % of the sweep, so a pause doesn't race a
  concurrent update."
  [system id phase]
  (-> (pull-job-in-phase* system id phase)
      (ac/or-timeout! 10 TimeUnit/SECONDS)))

(deftest pause-resume-test
  (with-system [{:blaze/keys [job-scheduler] :as system} (config (new-tmp-dir!))]

    (let [{:keys [id]} @(js/create-job
                         job-scheduler
                         (job-disk-perf/job (bt/offset-date-time)
                                            (assoc tiny-params :phase-duration 10M)))]

      (testing "the job is running"
        (given @(jtu/pull-job system :in-progress/incremented)
          jtu/combined-status := :in-progress/incremented))

      @(pull-job-in-phase system id "rand-read")

      (testing "the job can be paused"
        (given @(js/pause-job job-scheduler id)
          jtu/combined-status := :on-hold/paused))

      (testing "pausing stops the benchmark"
        (is (jtu/await-no-running-jobs job-scheduler)))

      (testing "resuming restarts the benchmark"
        (given @(js/resume-job job-scheduler id)
          jtu/combined-status := :in-progress/resumed))

      @(js/cancel-job job-scheduler id)

      (testing "the job ends up cancelled with finished sub status"
        (given @(jtu/pull-job system :cancelled/finished)
          jtu/combined-status := :cancelled/finished))

      (testing "the resumed job isn't started again"
        (is (not-any? #{:in-progress/started}
                      (->> @(jtu/pull-job-history system id)
                           (map jtu/combined-status)
                           (drop-while #(not= :in-progress/resumed %)))))))))

(defn- resumed-job [params]
  (assoc (job-disk-perf/job (bt/offset-date-time) params)
         :status #fhir/code "in-progress"
         :statusReason job-util/resumed-status-reason))

(defn- await-cancelled
  "Waits until `cancelled?` returns an anomaly and returns it, or returns a
  fault after 10 seconds."
  [cancelled?]
  (loop [n 1000]
    (or (cancelled?)
        (if (zero? n)
          (ba/fault "not cancelled")
          (do (Thread/sleep 10) (recur (dec n)))))))

(defn- run-until-cancelled
  "Returns a function like `engine/run!` that delivers `running` and runs until
  it's cancelled."
  [running]
  (fn [_ _ _ cancelled?]
    (deliver running ::running)
    (await-cancelled cancelled?)))

(deftest resume-test
  (let [running (promise)]
    (with-redefs [engine/run! (run-until-cancelled running)]
      (with-system [{:blaze/keys [job-scheduler] :as system} (config (new-tmp-dir!))]

        (let [{:keys [id]} @(js/create-job job-scheduler (resumed-job tiny-params))]

          (testing "the benchmark is restarted"
            (is (= ::running (deref running 10000 ::timeout))))

          (testing "the job stays resumed"
            (given @(jtu/pull-job system id :in-progress/resumed)
              jtu/combined-status := :in-progress/resumed))

          @(js/cancel-job job-scheduler id)

          (testing "the job ends up cancelled with finished sub status"
            (given @(jtu/pull-job system id :cancelled/finished)
              jtu/combined-status := :cancelled/finished))

          (testing "job history"
            (given @(jtu/pull-job-history system id)
              count := 3
              [0 jtu/combined-status] := :in-progress/resumed
              [1 jtu/combined-status] := :cancelled/requested
              [2 jtu/combined-status] := :cancelled/finished)))))))

(deftest cancellation-test
  (with-system [{:blaze/keys [job-scheduler] :as system} (config (new-tmp-dir!))]

    (let [{:keys [id]} @(js/create-job
                         job-scheduler
                         (job-disk-perf/job (bt/offset-date-time)
                                            (assoc tiny-params :phase-duration 10M)))]

      (testing "the job is running"
        (given @(jtu/pull-job system :in-progress/incremented)
          jtu/combined-status := :in-progress/incremented))

      @(js/cancel-job job-scheduler id)

      (testing "the job ends up cancelled with finished sub status"
        (given @(jtu/pull-job system :cancelled/finished)
          jtu/combined-status := :cancelled/finished)))))

(deftest shutdown-test
  (with-system [{:blaze/keys [job-scheduler] :as system} (config (new-tmp-dir!))]

    @(js/create-job job-scheduler
                    (job-disk-perf/job (bt/offset-date-time)
                                       (assoc tiny-params :phase-duration 10M)))

    (testing "the job is running"
      (given @(jtu/pull-job system :in-progress/incremented)
        jtu/combined-status := :in-progress/incremented))

    (let [halted (future (ig/halt! system [:blaze/job-scheduler]) ::halted)]

      (testing "halting the job scheduler returns before the benchmark ends"
        (is (= ::halted (deref halted 5000 ::timeout))))

      @halted

      (testing "the job stays on-hold after it ended"
        (given (last @(jtu/pull-job-history system))
          jtu/combined-status := :on-hold/orderly-shutdown)))))

(deftest paused-job-test
  (with-system [{:blaze/keys [job-scheduler] :as system} (config (new-tmp-dir!))]

    (let [{:keys [id]} @(js/create-job
                         job-scheduler
                         (job-disk-perf/job (bt/offset-date-time)
                                            (assoc tiny-params :phase-duration 1M)))]

      @(pull-job-in-phase system id "rand-read")

      (testing "the job can be paused"
        (given @(js/pause-job job-scheduler id)
          jtu/combined-status := :on-hold/paused))

      (testing "the benchmark ends"
        (is (jtu/await-no-running-jobs job-scheduler)))

      (testing "the job stays paused after it ended"
        (given (last @(jtu/pull-job-history system))
          jtu/combined-status := :on-hold/paused)))))

(deftest benchmark-error-test
  (with-redefs [engine/run! (fn [_ _ _ _] (ba/fault "fault-181402"))]
    (with-system [{:blaze/keys [job-scheduler] :as system} (config (new-tmp-dir!))]

      @(js/create-job job-scheduler (job-disk-perf/job (bt/offset-date-time) tiny-params))

      (testing "the job has failed"
        (given @(jtu/pull-job system :failed)
          jtu/combined-status := :failed
          job-util/error-msg := "fault-181402")))))

(deftest cancellation-at-the-end-of-the-benchmark-test
  (let [job-id (promise)]
    (with-system [{:blaze/keys [job-scheduler] :as system} (config (new-tmp-dir!))]
      (with-redefs [engine/run! (fn [_ _ _ _]
                                  @(js/cancel-job job-scheduler @job-id)
                                  {})]

        (deliver job-id (:id @(js/create-job job-scheduler
                                             (job-disk-perf/job (bt/offset-date-time)
                                                                tiny-params))))

        (testing "the cancellation is finished"
          (given @(jtu/pull-job system :cancelled/finished)
            jtu/combined-status := :cancelled/finished))))))

(deftest benchmark-error-after-cancellation-request-test
  (let [job-id (promise)]
    (with-system [{:blaze/keys [job-scheduler] :as system} (config (new-tmp-dir!))]
      (with-redefs [engine/run! (fn [_ _ _ _]
                                  @(js/cancel-job job-scheduler @job-id)
                                  (ba/fault "fault-165420"))]

        (deliver job-id (:id @(js/create-job job-scheduler
                                             (job-disk-perf/job (bt/offset-date-time)
                                                                tiny-params))))

        (testing "the cancellation is finished with the error"
          (given @(jtu/pull-job system :cancelled/finished)
            jtu/combined-status := :cancelled/finished
            job-util/error-msg := "fault-165420"))))))

(defn- complete-directly
  "Completes `job` by updating it directly on `admin-node`, like its first
  execution would do, bypassing the job handler."
  [admin-node job]
  (d/transact
   admin-node
   [[:put (-> (assoc job :status #fhir/code "completed")
              (dissoc :statusReason))]]))

(defn- transition-bug-msg [id from to]
  (format "Job `%s` can't transition from `%s` to `%s`. This is a bug in Blaze. Please report it at https://github.com/samply/blaze/issues."
          id from to))

(deftest failing-progress-update-test
  (testing "the benchmark of an outdated resumed job stops on its first progress update"
    (let [running (promise)
          progress-gate (promise)
          stopped (promise)]
      (with-redefs [engine/run! (fn [_ _ progress! cancelled?]
                                  (deliver running ::running)
                                  @progress-gate
                                  (progress! :seq-write 0.5)
                                  (deliver stopped (await-cancelled cancelled?))
                                  @stopped)]
        (with-system [{:blaze/keys [job-scheduler] :blaze.db.admin/keys [node]
                       :as system}
                      (config (new-tmp-dir!))]

          (let [{:keys [id] :as job} @(js/create-job job-scheduler (resumed-job tiny-params))]

            (testing "the benchmark is restarted"
              (is (= ::running (deref running 10000 ::timeout))))

            @(complete-directly node job)

            (with-global-log-capture [logged (transition-bug-msg id "completed" "completed")]
              (deliver progress-gate ::open)

              (testing "the benchmark stops"
                (given (deref stopped 20000 ::timeout)
                  ::anom/category := ::anom/interrupted))

              (testing "the execution of the job ends"
                (is (jtu/await-no-running-jobs job-scheduler)))

              (testing "no transition conflict is logged"
                (is (= ::not-logged (deref logged 1000 ::not-logged)))))

            (testing "the job stays completed"
              (given (last @(jtu/pull-job-history system id))
                jtu/combined-status := :completed))))))))

(deftest cancellation-while-paused-job-stops-test
  (testing "a paused job cancelled before its benchmark stopped stays cancelled"
    (let [running (promise)
          stop-gate (promise)]
      (with-redefs [engine/run! (fn [_ _ _ cancelled?]
                                  (deliver running ::running)
                                  @stop-gate
                                  (cancelled?))]
        (with-system [{:blaze/keys [job-scheduler] :as system} (config (new-tmp-dir!))]

          (let [{:keys [id]} @(js/create-job job-scheduler
                                             (job-disk-perf/job (bt/offset-date-time)
                                                                tiny-params))]

            (testing "the benchmark is running"
              (is (= ::running (deref running 10000 ::timeout))))

            (given @(js/pause-job job-scheduler id)
              jtu/combined-status := :on-hold/paused)

            (given @(js/cancel-job job-scheduler id)
              jtu/combined-status := :cancelled/finished)

            (with-global-log-capture [logged (transition-bug-msg id "cancelled/finished" "cancelled/finished")]
              (deliver stop-gate ::open)

              (testing "the execution of the job ends"
                (is (jtu/await-no-running-jobs job-scheduler)))

              (testing "no transition conflict is logged"
                (is (= ::not-logged (deref logged 1000 ::not-logged)))))

            (testing "the job stays cancelled"
              (given @(jtu/pull-job-history system id)
                count := 4
                [0 jtu/combined-status] := :ready
                [1 jtu/combined-status] := :in-progress/started
                [2 jtu/combined-status] := :on-hold/paused
                [3 jtu/combined-status] := :cancelled/finished))))))))

(defn- paused-in-rand-read
  "Returns `job` with the progress outputs of a job paused at 80 % of the
  random read phase."
  [job]
  (let [system (canonical/url "CodeSystem/DiskPerfJobOutput")]
    (assoc job :output [(job-util/task-output system "current-phase" #fhir/code "rand-read")
                        (job-util/task-output system "phase-progress" #fhir/unsignedInt 80)])))

(defn- config-without-clock-offset
  "Returns the config with a clock that isn't ahead of the transaction clock,
  so that progress updates are throttled."
  [dir]
  (assoc-in (config dir) [:blaze.test/offset-clock :offset-seconds] 0))

(deftest resumed-job-progress-test
  (testing "the outdated progress of a resumed job is replaced by its first progress update immediately"
    (let [progressed (promise)]
      (with-redefs [engine/run! (fn [_ _ progress! cancelled?]
                                  (progress! :seq-write 0.0)
                                  (deliver progressed ::progressed)
                                  (await-cancelled cancelled?))]
        (with-system [{:blaze/keys [job-scheduler] :blaze.db.admin/keys [node]
                       :as system}
                      (config-without-clock-offset (new-tmp-dir!))]

          (let [{:keys [id]} @(js/create-job job-scheduler
                                             (paused-in-rand-read (resumed-job tiny-params)))]

            (testing "the benchmark reports its first progress"
              (is (= ::progressed (deref progressed 10000 ::timeout))))

            (testing "the job shows the progress of the restarted benchmark"
              (given @(job-util/pull-job node id)
                jtu/combined-status := :in-progress/incremented
                [#(output-value % "current-phase") :value] := "seq-write"
                [#(output-value % "phase-progress") :value] := 0))

            @(js/cancel-job job-scheduler id)

            (testing "the job ends up cancelled"
              (given @(jtu/pull-job system id :cancelled/finished)
                jtu/combined-status := :cancelled/finished))))))))
