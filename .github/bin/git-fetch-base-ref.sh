#!/bin/bash

set -euo pipefail

if [ -z "${GITHUB_BASE_REF:-}" ] || [ "$GITHUB_BASE_REF" == master ]; then
    echo >&2 "GITHUB_BASE_REF is not set or is master, not fetching it"
    exit 0
fi

base_ref="refs/remotes/origin/${GITHUB_BASE_REF}"
if git show-ref --verify --quiet "$base_ref"; then
    echo >&2 "Using base ref already fetched by checkout: $base_ref"
    exit 0
fi

git fetch --no-tags --prune origin "+refs/heads/${GITHUB_BASE_REF}:${base_ref}"
