data/patient-everything.csv: patient-everything.js
	k6 run patient-everything.js

data/patient-graph.csv: patient-graph.js
	k6 run patient-graph.js

# Systems the transaction and on-call tests are run on. The committed results of
# the transaction test are in data/transaction/<system>/<version>.csv, one file
# per Blaze version, and the ones of the on-call test in data/on-call/<system>.csv.
TRANSACTION_SYSTEMS := LEA47 LEA79 A5N46 A5N46-O1

# The transaction test is run several times, because single runs vary. Each run
# is kept in data/raw/transaction/<system> and data/transaction/<system> holds
# their median.
TRANSACTION_RUNS ?= 1 2 3

# The on-call test is run several times for the same reason.
ON_CALL_RUNS ?= 1 2 3

# Runs the transaction test of the system SYSTEM against Blaze VERSION, a
# release like 1.10.0. Without a VERSION, the development build blaze:latest is
# tested. IMAGE overrides the image, like IMAGE=samply/blaze:main. Every run needs an empty server, so the Blaze of the system, which
# runs on the same host via its docker-compose-<system>.yml, is restarted with
# an empty database first. See transaction.sh.
transaction:
ifndef SYSTEM
	$(error SYSTEM is required, one of: $(TRANSACTION_SYSTEMS))
endif
	RUNS="$(TRANSACTION_RUNS)" ./transaction.sh $(SYSTEM) $(VERSION)

# Runs the load test of the doctors on call example of the system SYSTEM against
# Blaze VERSION, with the same variables as the transaction test. The results
# replace the ones of the previous version. See on-call.sh.
on-call:
ifndef SYSTEM
	$(error SYSTEM is required, one of: $(TRANSACTION_SYSTEMS))
endif
	RUNS="$(ON_CALL_RUNS)" ./on-call.sh $(SYSTEM) $(VERSION)

all: data/patient-everything.csv data/patient-graph.csv

# Not part of `all`: this test reports through the k6 summary and its thresholds
# rather than a CSV, and it requires an empty server.
patient-ui: patient-ui.js
	k6 run patient-ui.js

.PHONY: all transaction on-call patient-ui
