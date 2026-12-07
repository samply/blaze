#!/bin/bash
set -euo pipefail

archive="trivy_${TRIVY_VERSION#v}_Linux-64bit.tar.gz"
url="https://github.com/aquasecurity/trivy/releases/download/$TRIVY_VERSION/$archive"
curl -sSfL "$url" > trivy.tar.gz
curl -sSfL "$url.sigstore.json" > trivy.tar.gz.sigstore.json
cosign verify-blob trivy.tar.gz \
  --bundle trivy.tar.gz.sigstore.json \
  --certificate-identity "https://github.com/aquasecurity/trivy/.github/workflows/reusable-release.yaml@refs/tags/$TRIVY_VERSION" \
  --certificate-oidc-issuer "https://token.actions.githubusercontent.com"

tar -xzf trivy.tar.gz trivy
mkdir -p ~/.local/bin/
mv ./trivy ~/.local/bin/trivy
