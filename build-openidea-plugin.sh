#!/usr/bin/env bash
set -euo pipefail

project_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
exec "$project_dir/gradlew" --project-dir "$project_dir" --console=plain \
  :navigation-flow-diagram:openidea-plugin:bundleOpenIdea "$@"
