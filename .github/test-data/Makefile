kds-testdata-2024.0.1.zip:
	wget -q https://github.com/medizininformatik-initiative/mii-testdata/releases/download/v1.0.1/kds-testdata-2024.0.1.zip

kds-testdata-2024.0.1: kds-testdata-2024.0.1.zip
	unzip kds-testdata-2024.0.1.zip

kds-testdata-2024.0.1/tx: kds-testdata-2024.0.1
	mkdir kds-testdata-2024.0.1/tx
	cp kds-testdata-2024.0.1/resources/Bundle-mii-exa-test-data-bundle.json kds-testdata-2024.0.1/tx

# Synthetic data examples of HL7 Europe generated with SYNDERAI
# (https://synderai.net/index.php?menu=downloads)
SYNDERAI_VERSION := 5.0.0+20261011
SYNDERAI_PACKAGES := EPS HDR LAB
SYNDERAI_CHECKSUM_EPS := bc8c729458f967bd392a0a00baaff6c08ca329ea27a04f21b789e4b346be0afe
SYNDERAI_CHECKSUM_HDR := dbc7eb529eb7eefb82cd3226fd5d842104c3fd26445c1cb6a23dd12271aef8e2
SYNDERAI_CHECKSUM_LAB := 05e6c0e58593cf9d1532818e65902ceeb613f50d5a9e861fffb498f22056bef0
SYNDERAI_JQ := ../integration-test-synderai

synderai/%/package.tar.gz:
	mkdir -p synderai/$*
	curl -sSfL --retry 5 --retry-all-errors --retry-delay 5 -o $@ "https://synderai.net/examples/$*/$(subst +,%2B,$(SYNDERAI_VERSION))/package.tar.gz"
	echo "$(SYNDERAI_CHECKSUM_$*)  $@" | sha256sum -c

synderai/%/package: synderai/%/package.tar.gz
	tar --warning=no-unknown-keyword -xzf $< -C synderai/$*

# One transaction bundle per document, creating the resources of the document
synderai/tx: $(SYNDERAI_PACKAGES:%=synderai/%/package)
	mkdir -p $@
	$(foreach p,$(SYNDERAI_PACKAGES),jq -c -f $(SYNDERAI_JQ)/doc-to-tx.jq synderai/$(p)/package/Bundle-*.json > $@/$(p).ndjson;)

# Transaction bundles creating the documents themselves as Bundle resources
synderai/docs: $(SYNDERAI_PACKAGES:%=synderai/%/package)
	mkdir -p $@/chunks
	$(foreach p,$(SYNDERAI_PACKAGES),jq -c . synderai/$(p)/package/Bundle-*.json | split -l 20 -a 4 - $@/chunks/$(p)-;)
	for f in $@/chunks/*; do jq -cs -f $(SYNDERAI_JQ)/docs-to-tx.jq "$$f" >> $@/documents.ndjson; done
	rm -r $@/chunks

synderai: synderai/tx synderai/docs

clean:
	rm -rf kds-testdata-2024.0.1
	rm kds-testdata-2024.0.1.zip
	rm -rf synderai

.PRECIOUS: synderai/%/package.tar.gz

.PHONY: clean synderai
