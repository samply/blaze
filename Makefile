MODULES := $(wildcard modules/*)

$(MODULES):
	$(MAKE) -C $@ $(MAKECMDGOALS)

fmt-root:
	cljfmt --file-pattern "\.(clj|edn)?$$" check build dev profiling resources src test build.clj deps.edn tests.edn

fmt: $(MODULES) fmt-root

lint-workflows:
	actionlint

lint-shell:
	./scripts/lint-shell.sh

lint-root: lint-workflows lint-shell
	clj-kondo --lint build dev src test deps.edn build.clj deps_prep.clj

lint: $(MODULES) lint-root

build-ig:
	$(MAKE) -C modules/ig build

prep:
	$(MAKE) -C modules/module-base prep
	clojure -Sthreads 1 -X:deps prep

test-root: prep
	clojure -Sthreads 1 -M:test:kaocha --profile :ci

test: $(MODULES) test-root

test-focus: prep
	clojure -Sthreads 1 -M:test:kaocha --profile :ci --focus "$(FOCUS)"

test-coverage: $(MODULES)

clean-root:
	rm -rf .clj-kondo/.cache .cpcache target

clean: $(MODULES) clean-root

build-frontend:
	$(MAKE) -C modules/frontend build

build-frontend-image: build-frontend
	docker build -t blaze-frontend:latest modules/frontend

build-ingress:
	$(MAKE) -C modules/ingress all

uberjar: prep
	clojure -T:build uber

build-image: uberjar
	docker build -t blaze:latest .

build-all: build-image build-frontend-image build-ingress

outdated:
	clojure -M:outdated

deps-tree:
	clojure -X:deps tree

deps-list:
	clojure -X:deps list

# The second command downloads org.clojure/tools.deps.cli, the tooling pinned by
# the installed Clojure CLI itself. Every module prep target uses it via
# `clojure -X:deps prep`, but the in-process basis resolution of :deps-prep
# never resolves it.
deps-prep:
	clojure -T:deps-prep run
	clojure -X:deps list > /dev/null

emacs-repl: prep
	clj -M:test:emacs-repl

cloc-prod-root:
	cloc src

cloc-prod: $(MODULES) cloc-prod-root

cloc-test-root:
	cloc dev profiling test .github

cloc-test: $(MODULES) cloc-test-root

.PHONY: $(MODULES) lint-root lint-shell lint build-ig prep \
    test-root test test-focus test-coverage clean-root clean build-frontend \
    build-frontend-image build-ingress uberjar build-all \
	outdated deps-tree deps-list deps-prep emacs-repl cloc-prod cloc-test
