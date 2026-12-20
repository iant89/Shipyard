#!/usr/bin/env bash
# Updates a docker compose install of Shipyard to a newer commit of its branch.
#
#   scripts/self-update.sh [commit]     # default: the latest commit on the checked-out branch
#
# Shipyard runs this in a short-lived helper container when an administrator
# clicks Update (Settings → Shipyard updates); it can also be run on the host.
#
# Steps: fetch, fast-forward the checkout (local edits such as port changes are
# kept; untracked files in the way are moved to platform-update/displaced and
# put back if the update does not succeed), build the new image while the old
# version keeps running, back up the database, restart, and wait for the health
# check. If the build fails nothing is restarted; if the new version is not
# healthy, the previous image, database and checkout are restored.
#
# Progress goes to <state dir>/update.log and the outcome to <state dir>/status.json,
# where <state dir> is $SHIPYARD_UPDATE_STATE_DIR or <host data dir>/platform-update.
set -euo pipefail

# Run from a copy: the checkout (and this file) changes underneath us.
if [[ -z "${SHIPYARD_SELF_UPDATE_COPY:-}" ]]; then
  root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
  copy="$(mktemp "${TMPDIR:-/tmp}/shipyard-self-update.XXXXXX")"
  cp "${BASH_SOURCE[0]}" "$copy"
  SHIPYARD_SELF_UPDATE_COPY="$copy" SHIPYARD_ROOT="$root" exec bash "$copy" "$@"
fi
trap 'rm -f "$SHIPYARD_SELF_UPDATE_COPY"' EXIT

ROOT="${SHIPYARD_ROOT:?}"
cd "$ROOT"

env_value() { # value of KEY in .env, if set
  [[ -f .env ]] && sed -n "s/^$1=//p" .env | tail -n1 | sed -e 's/^"\(.*\)"$/\1/' -e "s/^'\(.*\)'$/\1/" || true
}
HOST_DATA="$(env_value SHIPYARD_HOST_DATA)"
HOST_DATA="${HOST_DATA:-/var/lib/shipyard}"
DATA_DIR="${SHIPYARD_UPDATE_DATA_DIR:-$HOST_DATA}"           # the data dir as seen by this script
STATE_DIR="${SHIPYARD_UPDATE_STATE_DIR:-$DATA_DIR/platform-update}"
HEALTH_TIMEOUT="${SHIPYARD_UPDATE_HEALTH_TIMEOUT:-300}"       # seconds
IMAGE="shipyard:latest"
ROLLBACK_IMAGE="shipyard:rollback"

mkdir -p "$STATE_DIR"
LOG="$STATE_DIR/update.log"
: > "$LOG"

git() { command git -c safe.directory="$ROOT" "$@"; }
now() { date -u +%Y-%m-%dT%H:%M:%SZ; }
log() { printf '[%s] %s\n' "$(now)" "$*" | tee -a "$LOG"; }
json() { local s=${1//\\/\\\\}; s=${s//\"/\\\"}; s=${s//$'\n'/ }; printf '"%s"' "$s"; }

STARTED="$(now)"
FROM=""
TO=""
status() { # state message [finished]
  local tmp="$STATE_DIR/.status.json.$$"
  {
    printf '{"state":%s,"fromSha":%s,"toSha":%s,"message":%s,"startedAt":%s,"finishedAt":%s}\n' \
      "$(json "$1")" "$(json "$FROM")" "$(json "$TO")" "$(json "$2")" "$(json "$STARTED")" \
      "$([[ -n "${3:-}" ]] && json "$(now)" || echo null)"
  } > "$tmp"
  mv "$tmp" "$STATE_DIR/status.json"
}
finish() { # state message
  [[ "$1" == SUCCEEDED ]] || restore_displaced
  log "$2"
  status "$1" "$2" done
  exit "$([[ $1 == SUCCEEDED ]] && echo 0 || echo 1)"
}

# Puts back the untracked files that were moved aside for the update. Runs from
# finish unless the update succeeded: then the checkout is as it was.
restore_displaced() {
  [[ -n "${moved_files:-}" ]] || return 0
  log "Restoring untracked files from $displaced"
  while IFS= read -r f; do
    [[ -n "$f" ]] || continue
    if [[ ! -e "$displaced/$f" ]]; then
      continue
    fi
    if [[ -e "$ROOT/$f" ]]; then
      log "$f is in the way again; keeping the copy in $displaced"
    elif mkdir -p "$ROOT/$(dirname "$f")" && mv "$displaced/$f" "$ROOT/$f" >>"$LOG" 2>&1; then
      log "Restored $f"
    else
      log "Could not restore $f from $displaced"
    fi
  done <<< "$moved_files"
  return 0
}

container() { docker compose ps -q shipyard 2>/dev/null | head -n1; }
wait_healthy() {
  local deadline=$((SECONDS + HEALTH_TIMEOUT)) id health
  while (( SECONDS < deadline )); do
    id="$(container)"
    if [[ -n "$id" ]]; then
      health="$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$id" 2>/dev/null || true)"
      case "$health" in
        healthy) return 0 ;;
        unhealthy|exited|dead) log "Container is $health"; return 1 ;;
      esac
    fi
    sleep 3
  done
  log "Not healthy after ${HEALTH_TIMEOUT}s"
  return 1
}

status RUNNING "Starting update"

BRANCH="$(git rev-parse --abbrev-ref HEAD)"
[[ "$BRANCH" != HEAD ]] || finish FAILED "The checkout in $ROOT is not on a branch; check out a branch to enable updates."
FROM="$(git rev-parse HEAD)"

log "Fetching origin/$BRANCH"
git fetch --quiet origin "$BRANCH" >>"$LOG" 2>&1 || finish FAILED "Could not fetch $BRANCH from origin; see the log."
TO="$(git rev-parse --verify --quiet "${1:-FETCH_HEAD}^{commit}" || true)"
[[ -n "$TO" ]] || { TO="${1:-}"; finish FAILED "Commit ${1:-FETCH_HEAD} was not found on origin/$BRANCH."; }
git merge-base --is-ancestor "$TO" FETCH_HEAD || finish FAILED "Commit ${TO:0:7} is not on origin/$BRANCH."
[[ "$TO" != "$FROM" ]] || finish SUCCEEDED "Already running ${TO:0:7}."
git merge-base --is-ancestor "$FROM" "$TO" \
  || finish FAILED "${TO:0:7} does not follow the installed ${FROM:0:7} (history was rewritten or the checkout has local commits); update manually."

status RUNNING "Updating ${FROM:0:7} → ${TO:0:7}"
log "Updating ${FROM:0:7} → ${TO:0:7} ($(git rev-list --count "$FROM..$TO") commits)"

# Untracked files in the way of the update (leftovers or local additions in the
# checkout) are moved to platform-update/displaced in the data directory: the
# update must write the files it brings, git cannot restore untracked files, and
# nothing is lost. finish puts them back unless the update succeeded. .env is
# never moved: an update that would take the configuration stops instead.
clash_list="$(LC_ALL=C comm -12 \
  <(git ls-files --others --exclude-standard | LC_ALL=C sort) \
  <(git diff --no-renames --name-only --diff-filter=A "$FROM" "$TO" | LC_ALL=C sort))"
moved_files=""
displaced=""
if [[ -n "$clash_list" ]]; then
  clashes="$(printf '%s\n' "$clash_list" | paste -sd' ' -)"
  if printf '%s\n' "$clash_list" | grep -Fxq '.env'; then
    finish FAILED "Untracked files in $ROOT would be overwritten by the update ($clashes); move or delete them and update again. Nothing was changed."
  fi
  displaced="$STATE_DIR/displaced/$(date -u +%Y%m%dT%H%M%S)"
  while IFS= read -r f; do
    [[ -n "$f" ]] || continue
    mkdir -p "$displaced/$(dirname "$f")" && mv "$ROOT/$f" "$displaced/$f" >>"$LOG" 2>&1 \
      || finish FAILED "Could not move the untracked files in $ROOT out of the way of the update ($f); nothing was changed. See the log."
    moved_files="${moved_files}${moved_files:+$'\n'}$f"
  done <<< "$clash_list"
  log "Moved untracked files to $displaced: $clashes"
fi

# Fast-forward, keeping local edits (e.g. ports set by the installer). The edits
# are stashed by hand instead of `git merge --autostash`, which older gits lack,
# and reapplied on top of the new commit.
STASHED=""
if [[ -n "$(git status --porcelain --untracked-files=no)" ]]; then
  git stash push --quiet --message "shipyard self-update $FROM" >>"$LOG" 2>&1 \
    || finish FAILED "Could not set the local changes in $ROOT aside; see the log. Nothing was changed."
  STASHED=1
fi
if ! merge_out="$(git merge --quiet --ff-only "$TO" 2>&1)"; then
  printf '%s\n' "$merge_out" >>"$LOG"
  [[ -n "$STASHED" ]] && { git stash pop --quiet >>"$LOG" 2>&1 || true; }
  finish FAILED "Could not fast-forward $ROOT to ${TO:0:7}${merge_out:+ (${merge_out%%$'\n'*})}; nothing was changed. See the log."
fi
[[ -n "$merge_out" ]] && printf '%s\n' "$merge_out" >>"$LOG"
if [[ -n "$STASHED" ]] && ! git stash pop --quiet >>"$LOG" 2>&1; then
  conflicts="$(git diff --name-only --diff-filter=U | paste -sd' ' -)"
  git reset --quiet --hard "$FROM" >>"$LOG" 2>&1 || true
  git stash pop --quiet >>"$LOG" 2>&1 || true
  if [[ -n "$conflicts" ]]; then
    finish FAILED "Local changes in $ROOT conflict with the update ($conflicts); nothing was changed."
  fi
  finish FAILED "Could not reapply the local changes in $ROOT to ${TO:0:7}; the checkout is back at ${FROM:0:7} and the changes are saved in the stash. See the log."
fi
revert_checkout() { git reset --quiet --keep "$FROM" >>"$LOG" 2>&1 || log "Could not move the checkout back to ${FROM:0:7}"; }

# Build first: if it fails, the running version is untouched.
if docker image inspect "$IMAGE" >/dev/null 2>&1; then docker tag "$IMAGE" "$ROLLBACK_IMAGE"; fi
log "Building the new image (this takes a few minutes)"
if ! SHIPYARD_COMMIT="$TO" docker compose build shipyard >>"$LOG" 2>&1; then
  revert_checkout
  finish FAILED "The build of ${TO:0:7} failed; Shipyard ${FROM:0:7} is still running. See the log."
fi

log "Stopping Shipyard and backing up the database"
docker compose stop shipyard >>"$LOG" 2>&1 || true
BACKUP="$STATE_DIR/backup"
rm -rf "$BACKUP" && mkdir -p "$BACKUP"
if [[ -d "$DATA_DIR/database" ]]; then cp -a "$DATA_DIR/database" "$BACKUP/database"; fi
printf '%s\n' "$FROM" > "$BACKUP/commit"

status RUNNING "Starting Shipyard ${TO:0:7}"
log "Starting Shipyard ${TO:0:7}"
# The network is external since it was pinned; make sure it exists (never changes an existing one).
if [[ -f scripts/network.sh ]]; then (source scripts/network.sh && shipyard_ensure_network) >>"$LOG" 2>&1 || true; fi
SHIPYARD_COMMIT="$TO" docker compose up -d >>"$LOG" 2>&1 || log "docker compose up reported an error"
if wait_healthy; then
  kept=""
  if [[ -n "${moved_files:-}" ]]; then
    kept=" The untracked files in the way ($clashes) were moved to platform-update/displaced in the data directory."
  fi
  finish SUCCEEDED "Updated to ${TO:0:7}.${kept}"
fi

log "Rolling back to ${FROM:0:7}"
status RUNNING "Rolling back to ${FROM:0:7}"
docker compose stop shipyard >>"$LOG" 2>&1 || true
if [[ -d "$BACKUP/database" ]]; then rm -rf "$DATA_DIR/database" && cp -a "$BACKUP/database" "$DATA_DIR/database"; fi
if docker image inspect "$ROLLBACK_IMAGE" >/dev/null 2>&1; then docker tag "$ROLLBACK_IMAGE" "$IMAGE"; fi
revert_checkout
SHIPYARD_COMMIT="$FROM" docker compose up -d >>"$LOG" 2>&1 || true
if wait_healthy; then
  finish ROLLED_BACK "${TO:0:7} did not become healthy; rolled back to ${FROM:0:7}. See the log."
fi
finish FAILED "${TO:0:7} did not become healthy and the rollback to ${FROM:0:7} is not healthy either. Check: docker compose logs shipyard"
