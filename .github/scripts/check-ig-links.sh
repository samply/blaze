#!/bin/bash
set -euo pipefail

# Checks that every link from the documentation into the Implementation Guide
# points to a file of the rendering. VitePress doesn't check these links itself,
# because they carry target="_self" to bypass its router, and the rendering is
# copied into the site only after VitePress built it.
#
# A link must point to a rendered page, not to a redirect stub. The template of
# the guide renders the pages into one directory per language, and puts at the
# root only stubs that use JavaScript to redirect to a page.
#
# Usage: check-ig-links.sh <dist-dir>

dist="$1"

links="$(grep -rhoE --include='*.html' --exclude-dir=fhir 'href="/fhir/[^"#?]*' "$dist" | sed 's|^href="||' | sort -u || true)"

if [ -z "$links" ]; then
  echo "🆘 found no links into the Implementation Guide in $dist"
  exit 1
fi

broken=0
while IFS= read -r link; do
  file="$dist$link"
  [[ "$file" == */ ]] && file="${file}index.html"
  if [ -f "$file" ] && grep -q '<title>Redirect File</title>' "$file"; then
    echo "🆘 $link is a redirect stub, link to the page in the directory of a language"
    broken=1
  elif [ -f "$file" ]; then
    echo "✅ $link resolves"
  else
    echo "🆘 $link doesn't resolve"
    broken=1
  fi
done <<< "$links"

exit "$broken"
