#!/usr/bin/env bash
set -euo pipefail

if [[ "${CI:-false}" == "true" ]]; then
  exit 0
fi

SCRIPTPATH=$(cd "$(dirname "$0")" && pwd -P)
cd "$SCRIPTPATH/.."

warn() {
  printf '\n*** WARNING: %s ***\n' "$1" >&2
  shift
  printf '%s\n' "$@" >&2
}

for repo in .transcription-service .investigations-platform; do
  if [[ ! -e "$repo/.git" ]]; then
    warn "$repo: checkout missing" \
      "Cannot check freshness. Run ./scripts/setup.sh to create the sibling checkout."
    continue
  fi

  echo "Checking $repo against latest origin/main..."
  if ! GIT_TERMINAL_PROMPT=0 git -C "$repo" fetch --quiet origin '+refs/heads/main:refs/remotes/origin/main'; then
    warn "$repo: fetch failed" \
      "Cannot verify freshness; continuing with the existing checkout."
    continue
  fi

  if ! counts=$(git -C "$repo" rev-list --left-right --count HEAD...refs/remotes/origin/main); then
    warn "$repo: comparison failed" \
      "Cannot verify freshness; continuing with the existing checkout."
    continue
  fi
  read -r ahead behind <<< "$counts"
  if [[ "$ahead" == 0 && "$behind" == 0 ]]; then
    continue
  fi

  if ! branch=$(git -C "$repo" rev-parse --abbrev-ref HEAD); then
    warn "$repo: cannot determine current branch" \
      "Checkout differs from origin/main; continuing without changing it."
    continue
  fi
  if [[ "$branch" == HEAD ]]; then
    branch="detached HEAD"
  fi

  if [[ "$branch" == main && "$ahead" == 0 ]]; then
    reason="STALE MAIN"
    guidance="Your main branch is behind origin/main. Update it when ready."
  elif [[ "$ahead" != 0 && "$behind" != 0 ]]; then
    reason="DIVERGED FROM ORIGIN/MAIN"
    guidance="Local commits and upstream changes differ; this may be intentional during parallel development."
  else
    reason="DIFFERS FROM ORIGIN/MAIN"
    guidance="Feature-branch or local work may be intentional during parallel development."
  fi
  warn "$repo: $reason" \
    "Branch: $branch; $ahead commit(s) ahead, $behind commit(s) behind origin/main." \
    "$guidance" \
    "Continuing without changing your branch or working files."
done
