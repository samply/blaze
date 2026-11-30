#!/bin/bash
set -euo pipefail

url="https://github.com/samply/blazectl/releases/download/$BLAZECTL_VERSION/blazectl-${BLAZECTL_VERSION#v}-linux-amd64.tar.gz"
curl -sSfL --retry 5 --retry-all-errors --retry-delay 5 -o blazectl.tar.gz "$url"
echo "$BLAZECTL_CHECKSUM blazectl.tar.gz" | sha256sum -c

tar -xzf blazectl.tar.gz
mkdir -p ~/.local/bin/
mv blazectl ~/.local/bin/blazectl
