#!/usr/bin/env bash
# Builds the signed bundle to upload to the Maven Central Portal
# (central.sonatype.com → Publish Component). See mobile/RELEASING.md.
#
#   SIGNING_GPG_KEY=<KEY_ID> mobile/android/scripts/central-bundle.sh
#     signs with the local gpg; its own dialog asks for the passphrase
#   (or ORG_GRADLE_PROJECT_signingKey / ORG_GRADLE_PROJECT_signingPassword on a machine without gpg)
#   → replayops/build/replayops-android-<v>-central.zip
#
# Needs JDK 17, Gradle and the Android SDK, like any build of the SDK.
set -euo pipefail
cd "$(dirname "$0")/.."
sign_args=()
if [ -n "${SIGNING_GPG_KEY:-}" ]; then sign_args=(-PsigningGpgKey="$SIGNING_GPG_KEY")
elif [ -z "${ORG_GRADLE_PROJECT_signingKey:-}" ]; then
  echo "set SIGNING_GPG_KEY (or ORG_GRADLE_PROJECT_signingKey): Maven Central refuses unsigned files" >&2; exit 1
fi

version=$(sed -n 's/.*SDK_VERSION = "\([^"]*\)".*/\1/p' replayops/src/main/kotlin/ai/replayops/sdk/ReplayOps.kt)
dir=replayops/build/maven-bundle
rm -rf "$dir"
gradle -q "${sign_args[@]}" :replayops:testReleaseUnitTest :replayops:publishReleasePublicationToBundleRepository

files="$dir/ai/replayops/replayops-android/$version"
for f in "$files"/*.{aar,pom,module,jar}; do
  [ -f "$f.asc" ] || { echo "missing signature: $f.asc" >&2; exit 1; }
done
for kind in "" "-sources" "-javadoc"; do
  [ -f "$files/replayops-android-$version$kind.$( [ -z "$kind" ] && echo aar || echo jar )" ] || { echo "missing replayops-android-$version$kind" >&2; exit 1; }
done

zip_path="$PWD/replayops/build/replayops-android-$version-central.zip"
rm -f "$zip_path"
# Only the version folder: the Portal builds maven-metadata.xml itself.
(cd "$dir" && zip -qr "$zip_path" "ai/replayops/replayops-android/$version")
unzip -l "$zip_path" | tail -n +4 | sed '$d' | sed '$d' | awk '{print $4}'
echo "upload: $zip_path"
