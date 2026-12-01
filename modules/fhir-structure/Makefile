FUZZ_SECONDS ?= 60

fmt:
	cljfmt --file-pattern "\.(clj|edn)?$$" check resources src test test-perf fuzz/clj build.clj deps.edn tests.edn

lint:
	clj-kondo --lint src test fuzz/clj build.clj deps.edn

prep:
	$(MAKE) -C ../module-base prep
	clojure -Sthreads 1 -X:deps prep :current true

test: prep
	clojure -Sthreads 1 -M:test:kaocha --profile :ci --skip-meta :mem-size

test-focus: prep
	clojure -Sthreads 1 -M:test:kaocha --profile :ci --focus "$(FOCUS)"

test-mem-size-normal-heap: prep
	clojure -Sthreads 1 -J-XX:+UseCompactObjectHeaders -J--sun-misc-unsafe-memory-access=allow -J-Xmx4g -M:test:kaocha --profile :ci --focus-meta :mem-size

test-mem-size-large-heap: prep
	clojure -Sthreads 1 -J-XX:+UseCompactObjectHeaders -J--sun-misc-unsafe-memory-access=allow -J-Xmx32g -M:test:kaocha --profile :ci --focus-meta :mem-size

test-coverage: prep
	clojure -Sthreads 1 -M:test:kaocha:coverage --skip-meta :mem-size

deps-tree:
	clojure -X:deps tree

deps-list:
	clojure -X:deps list

cloc-prod:
	cloc src java

cloc-test:
	cloc test

fuzz-json: prep
	fuzz/fuzz.sh JsonParserFuzzer $(FUZZ_SECONDS)

target/fuzz/seeds/CborParserFuzzer: fuzz/corpus/JsonParserFuzzer/*
	clojure -X:fuzz blaze.fhir.fuzz/write-cbor-seeds :in '"fuzz/corpus/JsonParserFuzzer"' :out '"$@"'

fuzz-cbor: prep target/fuzz/seeds/CborParserFuzzer
	fuzz/fuzz.sh CborParserFuzzer $(FUZZ_SECONDS)

clean:
	rm -rf .clj-kondo/.cache .cpcache target

.PHONY: fmt lint prep test test-focus test-coverage fuzz-json fuzz-cbor deps-tree deps-list cloc-prod cloc-test clean
