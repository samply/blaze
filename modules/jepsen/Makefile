fmt:
	cljfmt check src test deps.edn tests.edn

lint:
	clj-kondo --lint src test deps.edn

prep:
	$(MAKE) -C ../module-base prep
	clojure -Sthreads 1 -X:deps prep

test: prep
	clojure -Sthreads 1 -M:test:kaocha --profile :ci

test-focus: prep
	clojure -Sthreads 1 -M:test:kaocha --profile :ci --focus "$(FOCUS)"

test-coverage:
	true

deps-tree:
	clojure -X:deps tree

deps-list:
	clojure -X:deps list

# keeps nearly all threads waiting for a response
register-test-fast: prep
	clojure -M:register test --concurrency 32 --time-limit 60 -n localhost:8080 --delta-time 0.0002

register-test-slow: prep
	clojure -M:register test --concurrency 32 --time-limit 60 -n localhost:8080 --delta-time 0.01

# needs a Blaze with a tiny resource handle cache of about 17 entries, started
# with -Xmx2g and DB_RESOURCE_HANDLE_CACHE_SIZE_RATIO=0.000002, so that the cache
# keeps evicting the entries of the 8 patients worked on concurrently
independent-register-test: prep
	clojure -M:independent-register test --concurrency 32 --threads-per-key 4 --time-limit 60 -n localhost:8080 --delta-time 0.002

# keeps nearly all threads waiting for a response
resource-history-test-fast: prep
	clojure -M:resource-history test --concurrency 32 --time-limit 60 -n localhost:8080 --delta-time 0.0002

resource-history-test-slow: prep
	clojure -M:resource-history test --concurrency 32 --time-limit 60 -n localhost:8080 --delta-time 0.01

# keeps nearly all threads waiting for a response
multi-patient-test: prep
	clojure -M:multi-patient test --concurrency 32 --time-limit 60 -n localhost:8080 --delta-time 0.0002

# keeps nearly all threads waiting for a response
on-call-test: prep
	clojure -M:on-call test --concurrency 32 --time-limit 60 -n localhost:8080 --delta-time 0.0002

cloc-prod:
	cloc src

cloc-test:
	cloc test

clean:
	rm -rf .clj-kondo/.cache .cpcache target store

.PHONY: fmt lint prep test test-focus test-coverage deps-tree deps-list cloc-prod cloc-test clean
