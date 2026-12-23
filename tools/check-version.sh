#!/usr/bin/env bash
# Version-consistency gate: every version surface must agree with VERSION.
# NAME surfaces must equal VERSION; CODE surfaces must equal the derived
# versionCode (major*10000 + minor*100 + patch). Missing or unmatched
# surfaces fail loudly instead of passing silently.
set -u
cd "$(dirname "$0")/.."
fail=0
VERSION=$(tr -d ' \n' < VERSION)
IFS=. read -r MAJ MIN PAT <<< "$VERSION"
CODE=$((MAJ*10000 + MIN*100 + PAT))
echo "VERSION=$VERSION CODE=$CODE"

check_name() { # label, extracted value
  if [ -z "$2" ]; then echo "FAIL $1: not found"; fail=1
  elif [ "$2" != "$VERSION" ]; then echo "FAIL $1: $2 != $VERSION"; fail=1
  else echo "OK   $1: $2"; fi
}
check_code() {
  if [ -z "$2" ]; then echo "FAIL $1: not found"; fail=1
  elif [ "$2" != "$CODE" ]; then echo "FAIL $1: $2 != $CODE"; fail=1
  else echo "OK   $1: $2"; fi
}

check_name "Version.kt NAME" "$(grep -o 'const val NAME = "[^"]*"' app/src/main/java/com/rootsentinel/Version.kt | grep -o '[0-9][0-9.]*')"
check_code "Version.kt CODE" "$(grep -o 'const val CODE = [0-9]*' app/src/main/java/com/rootsentinel/Version.kt | grep -o '[0-9]*$')"
check_name "build.gradle.kts versionName" "$(grep -o 'versionName = "[^"]*"' app/build.gradle.kts | grep -o '[0-9][0-9.]*')"
check_code "build.gradle.kts versionCode" "$(grep -o 'versionCode = [0-9]*' app/build.gradle.kts | grep -o '[0-9]*$')"
check_name "SBOM.json component version" "$(python3 -c "import json;print(json.load(open('SBOM.json'))['metadata']['component']['version'])" 2>/dev/null)"
check_name "CHANGELOG latest heading" "$(grep -m1 -o '^## [0-9][0-9.]*' CHANGELOG.md | grep -o '[0-9][0-9.]*')"

# README must not hardcode a current-version number (it drifts).
if grep -q '当前版本：[0-9]' README.md; then
  echo "FAIL README: hardcoded current version"; fail=1
else
  echo "OK   README: no hardcoded current version"
fi

exit $fail
