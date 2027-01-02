#!/usr/bin/env bash
set -euo pipefail

# Cuts a resiliencia release: bumps the reactor version, commits, tags, and pushes the tag.
# Pushing the tag triggers .github/workflows/release.yml, which builds, signs, and publishes the
# publishable modules (core, patterns, compose, metrics, micrometer, opentelemetry, test) to Maven
# Central. The workflow waits for the approval of the `release` environment, and after that nothing
# else stops it. A published version can never be changed or removed.
#
# Usage: scripts/release.sh <version>   e.g. scripts/release.sh 1.0.0-beta.1

if [ $# -ne 1 ]; then
  echo "Usage: $0 <version>" >&2
  exit 1
fi

VERSION="$1"
TAG="v${VERSION}"

if [[ "$VERSION" == *SNAPSHOT* ]]; then
  echo "Refusing to release a SNAPSHOT version: Central rejects SNAPSHOT deployments." >&2
  exit 1
fi

if [ -n "$(git status --porcelain)" ]; then
  echo "Working tree is not clean. Commit or stash changes first." >&2
  exit 1
fi

CURRENT_BRANCH="$(git rev-parse --abbrev-ref HEAD)"
if [ "$CURRENT_BRANCH" != "main" ]; then
  echo "Refusing to release from branch '$CURRENT_BRANCH' (expected 'main')." >&2
  exit 1
fi

if git rev-parse "$TAG" >/dev/null 2>&1 || [ -n "$(git ls-remote --tags origin "refs/tags/$TAG")" ]; then
  echo "Tag $TAG already exists, here or on origin. Delete it only if that version was never published." >&2
  exit 1
fi

echo "Bumping reactor version to $VERSION..."
mvn -q org.codehaus.mojo:versions-maven-plugin:2.21.0:set \
  -DnewVersion="$VERSION" -DprocessAllModules=true -DgenerateBackupPoms=false

echo "Verifying the reactor still builds (compile, test, package sources/javadoc)..."
mvn -q clean verify

git add pom.xml resiliencia-*/pom.xml
BUMPED=false
# There is nothing to commit if the reactor already has this version.
if ! git diff --cached --quiet; then
  git commit -m "Release $VERSION"
  BUMPED=true
fi

read -r -p "About to tag $TAG and push it. Once approved in GitHub, $VERSION is published to Maven Central for good. Continue? [y/N] " CONFIRM
if [[ "$CONFIRM" != "y" && "$CONFIRM" != "Y" ]]; then
  echo "Aborted before tagging." >&2
  if [ "$BUMPED" = true ]; then
    echo "The version bump commit is still local; run 'git reset --hard HEAD~1' if you want to undo it." >&2
  fi
  exit 1
fi

git tag -a "$TAG" -m "Release $VERSION"
# Atomic, so the tag is not pushed alone if main is rejected, for example because it is out of date.
git push --atomic origin main "$TAG"

echo "Pushed $TAG. Approve the run: https://github.com/tec-eli/resiliencia/actions/workflows/release.yml."
echo "The Release workflow passes once $VERSION is published: https://central.sonatype.com/publishing."
