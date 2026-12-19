#!/usr/bin/env bash
# Shipyard Account Manager
# Reset the Shipyard administrator password and manage its minimum-length policy.

set -Eeuo pipefail
IFS=$'\n\t'

readonly SCRIPT_NAME="$(basename "$0")"
readonly DEFAULT_MIN_PASSWORD_LENGTH=10
readonly MIN_ALLOWED_LENGTH=1
readonly MAX_ALLOWED_LENGTH=128

RED=$'\033[0;31m'
GREEN=$'\033[0;32m'
YELLOW=$'\033[0;33m'
BLUE=$'\033[0;34m'
CYAN=$'\033[0;36m'
BOLD=$'\033[1m'
RESET=$'\033[0m'

SHIPYARD_ROOT=""
HOST_DATA=""
DATABASE=""
BACKUP_ROOT=""
RESTART_SERVICE_ON_EXIT=0

log()  { printf '%s[INFO]%s %s\n' "$BLUE" "$RESET" "$*"; }
ok()   { printf '%s[ OK ]%s %s\n' "$GREEN" "$RESET" "$*"; }
warn() { printf '%s[WARN]%s %s\n' "$YELLOW" "$RESET" "$*" >&2; }
fail() { printf '%s[FAIL]%s %s\n' "$RED" "$RESET" "$*" >&2; exit 1; }

cleanup() {
  if [[ "$RESTART_SERVICE_ON_EXIT" -eq 1 ]]; then
    printf '\n' >&2
    log "Starting the Shipyard service..."
    if (cd "$SHIPYARD_ROOT" && docker compose --progress tty start shipyard); then
      # Compose's TTY renderer animates in place. Clear its final progress line
      # before printing the script's own completion message.
      printf '\r\033[2K'
      ok "Shipyard service started."
    else
      printf '\r\033[2K' >&2
    warn "Could not automatically start Shipyard. Run: cd '$SHIPYARD_ROOT' && docker compose start shipyard"
    fi
  fi
}
trap cleanup EXIT

require_root() {
  [[ "$EUID" -eq 0 ]] || fail "Run this utility as root: sudo bash $SCRIPT_NAME"
}

resolve_installation() {
  local script_dir candidate
  script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

  for candidate in \
    "$PWD" \
    "$(cd "$script_dir/.." 2>/dev/null && pwd || true)" \
    "/opt/shipyard"; do
    if [[ -n "$candidate" && -f "$candidate/docker-compose.yml" && -f "$candidate/.env" ]]; then
      SHIPYARD_ROOT="$(cd "$candidate" && pwd)"
      break
    fi
  done

  [[ -n "$SHIPYARD_ROOT" ]] || fail "Could not locate Shipyard. Run this script from the Shipyard checkout or install it under /opt/shipyard."
  [[ -f "$SHIPYARD_ROOT/backend/src/main/java/dev/shipyard/auth/UserService.java" ]] || \
    fail "Shipyard source files were not found in $SHIPYARD_ROOT. A source checkout is required to change password policy."
  command -v docker >/dev/null 2>&1 || fail "Docker is required but was not found."
  (cd "$SHIPYARD_ROOT" && docker compose version >/dev/null 2>&1) || fail "Docker Compose v2 is required."

  local configured_data
  configured_data="$(sed -n 's/^SHIPYARD_HOST_DATA=//p' "$SHIPYARD_ROOT/.env" | tail -n 1)"
  configured_data="${configured_data%\"}"
  configured_data="${configured_data#\"}"
  configured_data="${configured_data%\'}"
  configured_data="${configured_data#\'}"
  HOST_DATA="${configured_data:-/var/lib/shipyard}"
  [[ "$HOST_DATA" = /* ]] || HOST_DATA="$SHIPYARD_ROOT/$HOST_DATA"

  DATABASE="$HOST_DATA/database/shipyard.db"
  BACKUP_ROOT="$HOST_DATA/platform-backups/account-manager"
  [[ -f "$DATABASE" ]] || fail "Shipyard database not found: $DATABASE"
}

current_minimum_length() {
  local value
  value="$(sed -n 's/^SHIPYARD_MIN_PASSWORD_LENGTH=//p' "$SHIPYARD_ROOT/.env" | tail -n 1)"
  value="${value:-$DEFAULT_MIN_PASSWORD_LENGTH}"
  [[ "$value" =~ ^[0-9]+$ ]] || value="$DEFAULT_MIN_PASSWORD_LENGTH"
  value=$((10#$value))
  (( value < MIN_ALLOWED_LENGTH )) && value=$MIN_ALLOWED_LENGTH
  (( value > MAX_ALLOWED_LENGTH )) && value=$MAX_ALLOWED_LENGTH
  printf '%s' "$value"
}

show_header() {
  clear 2>/dev/null || true
  printf '%s\n' "${CYAN}${BOLD}ââââââââââââââââââââââââââââââââââââââââââââââââââââââââââââ${RESET}"
  printf '%s\n' "${CYAN}${BOLD}â                  SHIPYARD ACCOUNT MANAGER                 â${RESET}"
  printf '%s\n' "${CYAN}${BOLD}ââââââââââââââââââââââââââââââââââââââââââââââââââââââââââââ¤${RESET}"
  printf '  Installation : %s\n' "$SHIPYARD_ROOT"
  printf '  Database     : %s\n' "$DATABASE"
  printf '  Min. length  : %s character(s)\n' "$(current_minimum_length)"
  printf '%s\n' "${CYAN}${BOLD}ââââââââââââââââââââââââââââââââââââââââââââââââââââââââââââ${RESET}"
  printf '\n'
}

ensure_argon2() {
  if python3 -c 'import argon2' >/dev/null 2>&1; then
    return
  fi

  log "Installing the Python Argon2 library required to generate compatible password hashes..."
  command -v apt-get >/dev/null 2>&1 || fail "python3-argon2 is missing and apt-get is unavailable. Install the Ubuntu package python3-argon2."
  apt-get update -qq
  apt-get install -y -qq python3-argon2 >/dev/null
  python3 -c 'import argon2' >/dev/null 2>&1 || fail "Could not install python3-argon2."
}

list_administrators() {
  python3 - "$DATABASE" <<'PY'
import sqlite3, sys
connection = sqlite3.connect(sys.argv[1])
try:
    rows = connection.execute(
        "SELECT username FROM users WHERE role = 'ADMINISTRATOR' ORDER BY created_at"
    ).fetchall()
    if not rows:
        print("<no administrator account found>")
    else:
        for (username,) in rows:
            print(username)
finally:
    connection.close()
PY
}

make_database_backup() {
  local label="$1" timestamp destination
  timestamp="$(date -u +%Y%m%dT%H%M%SZ)"
  mkdir -p "$BACKUP_ROOT"
  chmod 700 "$BACKUP_ROOT"
  destination="$BACKUP_ROOT/shipyard-${label}-${timestamp}.db"

  python3 - "$DATABASE" "$destination" <<'PY'
import os, sqlite3, sys
source_path, backup_path = sys.argv[1:]
source = sqlite3.connect(source_path)
try:
    target = sqlite3.connect(backup_path)
    try:
        source.backup(target)
        target.commit()
    finally:
        target.close()
finally:
    source.close()
os.chmod(backup_path, 0o600)
PY
  printf '%s' "$destination"
}

stop_service_if_running() {
  if (cd "$SHIPYARD_ROOT" && docker compose ps --status running --services | grep -qx 'shipyard'); then
    log "Stopping Shipyard briefly to perform a consistent database backup..."
    if (cd "$SHIPYARD_ROOT" && docker compose --progress tty stop shipyard); then
      printf '\r\033[2K'
      RESTART_SERVICE_ON_EXIT=1
    else
      printf '\r\033[2K' >&2
      fail "Could not stop the Shipyard service. No database changes were made."
    fi
  fi
}

prompt_password() {
  local first second
  printf '\n'
  read -r -s -p "New administrator password: " first </dev/tty || fail "Unable to read password from terminal."
  printf '\n' >/dev/tty
  read -r -s -p "Confirm new password: " second </dev/tty || fail "Unable to read password confirmation."
  printf '\n' >/dev/tty

  [[ -n "$first" ]] || fail "Password cannot be empty."
  [[ "$first" == "$second" ]] || fail "Passwords do not match."

  local minimum
  minimum="$(current_minimum_length)"
  (( ${#first} >= minimum )) || fail "Password must contain at least $minimum character(s) under the current policy."

  NEW_PASSWORD="$first"
  unset first second
}

reset_administrator_password() {
  local administrators username backup_file password_hash
  ensure_argon2

  administrators="$(list_administrators)"
  [[ "$administrators" != "<no administrator account found>" ]] || fail "No administrator account exists in the Shipyard database."

  printf '\n%sAdministrator account(s):%s\n' "$BOLD" "$RESET"
  printf '%s\n' "$administrators"
  printf '\n'
  read -r -p "Administrator username to reset: " username </dev/tty || fail "Unable to read username."
  [[ -n "$username" ]] || fail "A username is required."

  if ! printf '%s\n' "$administrators" | grep -Fqx -- "$username"; then
    fail "'$username' is not an administrator account in this Shipyard database."
  fi

  prompt_password
  password_hash="$(printf '%s' "$NEW_PASSWORD" | python3 -c '
import os, sys
from argon2.low_level import Type, hash_secret
password = sys.stdin.buffer.read()
encoded = hash_secret(password, os.urandom(16), time_cost=2, memory_cost=16384,
                      parallelism=1, hash_len=32, type=Type.ID, version=19)
sys.stdout.write(encoded.decode("ascii"))
')" || fail "Argon2id password hashing failed."
  unset NEW_PASSWORD

  printf '\n'
  warn "This will replace the password hash for administrator '$username'."
  read -r -p "Continue? [y/N]: " confirmation </dev/tty || confirmation=""
  if [[ ! "$confirmation" =~ ^[Yy]$ ]]; then
    unset password_hash
    log "Password reset cancelled."
    return
  fi

  stop_service_if_running
  backup_file="$(make_database_backup password-reset)"
  ok "Database backup created: $backup_file"

  python3 -c '
import sqlite3, sys
path, username = sys.argv[1:]
password_hash = sys.stdin.readline().rstrip("\n")
connection = sqlite3.connect(path)
try:
    cursor = connection.execute(
        "UPDATE users SET password_hash = ? WHERE username = ? AND role = ?",
        (password_hash, username, "ADMINISTRATOR"),
    )
    if cursor.rowcount != 1:
        connection.rollback()
        raise SystemExit("Expected to update exactly one administrator; no changes were committed.")
    connection.commit()
finally:
    connection.close()
  ' "$DATABASE" "$username" <<< "$password_hash"
  unset password_hash
  ok "Password hash updated using Argon2id (Spring Security-compatible parameters)."
  log "The Shipyard service will be started again when this utility exits."
}

patch_password_policy_source() {
  local backup_dir="$1"
  python3 - "$SHIPYARD_ROOT" "$backup_dir" <<'PY'
from pathlib import Path
import shutil, sys

root = Path(sys.argv[1])
backup_root = Path(sys.argv[2])

changes = {
    "backend/src/main/java/dev/shipyard/auth/UserService.java": (
        '''        if (password == null || password.length() < 10) {\n            throw new BadRequestException("Password must be at least 10 characters");\n        }''',
        '''        String configuredMinimum = System.getenv().getOrDefault("SHIPYARD_MIN_PASSWORD_LENGTH", "10");\n        int minimumLength;\n        try {\n            minimumLength = Integer.parseInt(configuredMinimum);\n        } catch (NumberFormatException ignored) {\n            minimumLength = 10;\n        }\n        minimumLength = Math.max(1, Math.min(128, minimumLength));\n        if (password == null || password.length() < minimumLength) {\n            throw new BadRequestException("Password must be at least " + minimumLength + " character(s)");\n        }'''
    ),
    "frontend/src/pages/LoginPage.tsx": (
        "description={setup ? 'At least 10 characters.' : undefined}",
        "description={setup ? 'Password length is configured by the server.' : undefined}"
    ),
    "frontend/src/pages/SettingsPage.tsx": (
        'description="At least 10 characters."',
        'description="Password length is configured by the server."'
    ),
}

pending = []
for relative, (old, new) in changes.items():
    path = root / relative
    if not path.is_file():
        raise SystemExit(f"Required Shipyard source file is missing: {path}")
    content = path.read_text(encoding="utf-8")
    if new in content:
        continue
    if old not in content:
        raise SystemExit(f"Could not safely identify the expected password-policy code in {path}. No source files were changed.")
    pending.append((path, content, content.replace(old, new, 1)))

for path, original, updated in pending:
    relative = path.relative_to(root)
    backup = backup_root / relative
    backup.parent.mkdir(parents=True, exist_ok=True)
    if not backup.exists():
        shutil.copy2(path, backup)
    path.write_text(updated, encoding="utf-8")
    print(f"Updated {relative}")

if not pending:
    print("Password-policy source is already configurable; no source edits were needed.")
PY
}

set_minimum_length_in_env() {
  local value="$1" env_file="$SHIPYARD_ROOT/.env"
  if grep -q '^SHIPYARD_MIN_PASSWORD_LENGTH=' "$env_file"; then
    sed -i "s/^SHIPYARD_MIN_PASSWORD_LENGTH=.*/SHIPYARD_MIN_PASSWORD_LENGTH=$value/" "$env_file"
  else
    printf '\nSHIPYARD_MIN_PASSWORD_LENGTH=%s\n' "$value" >> "$env_file"
  fi
  chmod 600 "$env_file"
}

configure_minimum_length() {
  local value backup_dir timestamp
  printf '\nCurrent minimum password length: %s\n' "$(current_minimum_length)"
  printf 'Enter a minimum length (%s-%s). Use 1 to effectively remove the length restriction.\n' "$MIN_ALLOWED_LENGTH" "$MAX_ALLOWED_LENGTH"
  read -r -p "Minimum length: " value </dev/tty || fail "Unable to read minimum length."
  [[ "$value" =~ ^[0-9]+$ ]] || fail "Minimum length must be a whole number."
  value=$((10#$value))
  (( value >= MIN_ALLOWED_LENGTH && value <= MAX_ALLOWED_LENGTH )) || fail "Minimum length must be between $MIN_ALLOWED_LENGTH and $MAX_ALLOWED_LENGTH."

  timestamp="$(date -u +%Y%m%dT%H%M%SZ)"
  backup_dir="$BACKUP_ROOT/source-$timestamp"
  mkdir -p "$backup_dir"
  chmod 700 "$BACKUP_ROOT" 2>/dev/null || true

  warn "Changing the password policy requires rebuilding the Shipyard application image."
  read -r -p "Apply a minimum password length of $value and rebuild Shipyard? [y/N]: " confirmation </dev/tty || confirmation=""
  [[ "$confirmation" =~ ^[Yy]$ ]] || { log "Policy change cancelled."; return; }

  patch_password_policy_source "$backup_dir"
  cp -p "$SHIPYARD_ROOT/.env" "$backup_dir/.env"
  set_minimum_length_in_env "$value"

  log "Building and restarting Shipyard with the updated password policy..."
  (cd "$SHIPYARD_ROOT" && docker compose --ansi never --progress plain up -d --build shipyard)
  ok "Password policy updated. Minimum length is now $value character(s)."
  log "Source backups: $backup_dir"
}

restore_default_policy() {
  local timestamp backup_dir
  timestamp="$(date -u +%Y%m%dT%H%M%SZ)"
  backup_dir="$BACKUP_ROOT/source-$timestamp"
  mkdir -p "$backup_dir"

  warn "The default Shipyard minimum password length is $DEFAULT_MIN_PASSWORD_LENGTH characters."
  read -r -p "Restore the default policy and rebuild Shipyard? [y/N]: " confirmation </dev/tty || confirmation=""
  [[ "$confirmation" =~ ^[Yy]$ ]] || { log "Policy restoration cancelled."; return; }

  patch_password_policy_source "$backup_dir"
  cp -p "$SHIPYARD_ROOT/.env" "$backup_dir/.env"
  set_minimum_length_in_env "$DEFAULT_MIN_PASSWORD_LENGTH"
  log "Rebuilding Shipyard with the default password policy..."
  (cd "$SHIPYARD_ROOT" && docker compose --ansi never --progress plain up -d --build shipyard)
  ok "Default minimum password length restored ($DEFAULT_MIN_PASSWORD_LENGTH characters)."
}

show_policy() {
  printf '\n%sPassword policy%s\n' "$BOLD" "$RESET"
  printf '  Minimum length : %s character(s)\n' "$(current_minimum_length)"
  printf '  Complexity     : No uppercase, lowercase, number, or symbol rules are enforced by the current backend validator.\n'
  printf '  Hashing        : Argon2id (Spring Security defaults).\n'
  printf '  Default        : %s characters.\n\n' "$DEFAULT_MIN_PASSWORD_LENGTH"
}

show_menu() {
  printf '%s\n' "  1) Reset administrator password"
  printf '%s\n' "  2) Remove minimum password-length requirement (set to 1)"
  printf '%s\n' "  3) Configure minimum password length"
  printf '%s\n' "  4) Restore default password policy (10 characters)"
  printf '%s\n' "  5) Display password policy"
  printf '%s\n' "  0) Exit"
  printf '\n'
}

main() {
  require_root
  resolve_installation
  show_header

  while true; do
    show_menu
    read -r -p "Select an option: " choice </dev/tty || choice="0"
    case "$choice" in
      1) reset_administrator_password ;;
      2)
        # Keep the same backed-up path as the custom policy action.
        timestamp="$(date -u +%Y%m%dT%H%M%SZ)"
        backup_dir="$BACKUP_ROOT/source-$timestamp"
        mkdir -p "$backup_dir"
        warn "This removes the 10-character minimum; passwords must still be non-empty."
        read -r -p "Apply a minimum length of 1 and rebuild Shipyard? [y/N]: " confirmation </dev/tty || confirmation=""
        if [[ "$confirmation" =~ ^[Yy]$ ]]; then
          patch_password_policy_source "$backup_dir"
          cp -p "$SHIPYARD_ROOT/.env" "$backup_dir/.env"
          set_minimum_length_in_env 1
          log "Building and restarting Shipyard..."
          (cd "$SHIPYARD_ROOT" && docker compose --ansi never --progress plain up -d --build shipyard)
          ok "Minimum password length set to 1 character."
        else
          log "Policy change cancelled."
        fi
        ;;
      3) configure_minimum_length ;;
      4) restore_default_policy ;;
      5) show_policy ;;
      0) log "Exiting."; break ;;
      *) warn "Invalid selection. Choose an option from 0 to 5." ;;
    esac
    printf '\n'
    read -r -p "Press Enter to continue..." _ </dev/tty || true
    show_header
  done
}

main "$@"