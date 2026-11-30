#!/usr/bin/env bash

set -euo pipefail

# --------------------------------------------------
# Deployment configuration
# --------------------------------------------------

APP_ROOT="/opt/xul-safe"
RELEASES_DIR="$APP_ROOT/releases"
CURRENT_LINK="$APP_ROOT/current"
CONFIG_DIR="$APP_ROOT/config"

SERVICE_NAME="xul-safe-backend.service"

LOCK_FILE="/run/lock/xul-safe-deploy.lock"
LOG_FILE="/var/log/xul-safe-deploy.log"

STARTUP_TIMEOUT=120
CHECK_INTERVAL=5
HTTP_TIMEOUT=3
REQUIRED_SUCCESSES=3
HEALTH_URL="http://127.0.0.1:8080/api/v1/auth/check-email"
HEALTH_EMAIL="deployment-check@example.invalid"
FRONTEND_DOMAIN="test.uniqrwanda.com"
FRONTEND_URL="https://$FRONTEND_DOMAIN/"

# --------------------------------------------------
# Logging functions
# --------------------------------------------------

log() {
    printf '[%s] [INFO] %s\n' \
        "$(date -u '+%Y-%m-%d %H:%M:%S UTC')" \
        "$*" | tee -a "$LOG_FILE"
}

fail() {
    printf '[%s] [ERROR] %s\n' \
        "$(date -u '+%Y-%m-%d %H:%M:%S UTC')" \
        "$*" | tee -a "$LOG_FILE" >&2

    exit 1
}

# --------------------------------------------------
# Privilege validation
# --------------------------------------------------

if [[ "$EUID" -ne 0 ]]; then
    echo "[ERROR] This script must be executed as root."
    exit 1
fi

umask 027

# --------------------------------------------------
# Argument validation
# --------------------------------------------------

if [[ "$#" -ne 5 ]]; then
    echo "Usage: $0 <commit-sha> <backend-package> <backend-checksum> <frontend-package> <frontend-checksum>"
    exit 1
fi

COMMIT_SHA="$1"
PACKAGE_FILE="$2"
CHECKSUM_FILE="$3"
FRONTEND_PACKAGE_FILE="$4"
FRONTEND_CHECKSUM_FILE="$5"

if [[ ! "$COMMIT_SHA" =~ ^[a-f0-9]{40}$ ]]; then
    fail "Invalid Git commit SHA."
fi

if [[ ! -f "$PACKAGE_FILE" ]]; then
    fail "Deployment package not found: $PACKAGE_FILE"
fi

if [[ ! -f "$CHECKSUM_FILE" ]]; then
    fail "Checksum file not found: $CHECKSUM_FILE"
fi

if [[ ! -f "$FRONTEND_PACKAGE_FILE" ]]; then
    fail "Frontend package not found: $FRONTEND_PACKAGE_FILE"
fi

if [[ ! -f "$FRONTEND_CHECKSUM_FILE" ]]; then
    fail "Frontend checksum file not found: $FRONTEND_CHECKSUM_FILE"
fi

RELEASE_DIR="$RELEASES_DIR/$COMMIT_SHA"

# --------------------------------------------------
# Deployment lock
# --------------------------------------------------

exec 9>"$LOCK_FILE"

if ! flock -n 9; then
    fail "Another deployment or rollback is in progress."
fi

log "Deployment lock acquired."
log "Target release: $COMMIT_SHA"

# --------------------------------------------------
# Server prerequisite validation
# --------------------------------------------------

for cmd in flock tar sha256sum readlink mktemp mv \
    ln install curl timeout unzip systemctl awk \
    sort diff grep tee stat find uniq cmp; do

    command -v "$cmd" >/dev/null 2>&1 \
        || fail "Required utility missing: $cmd"
done

[[ -d "$RELEASES_DIR" ]] \
    || fail "Releases directory does not exist."

[[ -f "$CONFIG_DIR/backend.env" ]] \
    || fail "Backend environment file is missing."

if [[ -e "$RELEASE_DIR" || -L "$RELEASE_DIR" ]]; then
    fail "Release already exists: $RELEASE_DIR"
fi

log "Server prerequisites validated."

# --------------------------------------------------
# Temporary staging directory
# --------------------------------------------------

STAGING_DIR="$(mktemp -d "$RELEASES_DIR/.staging.XXXXXX")"

cleanup() {
    if [[ -n "${STAGING_DIR:-}" && -d "$STAGING_DIR" ]]; then
        rm -rf -- "$STAGING_DIR"
    fi
}

trap cleanup EXIT

log "Staging directory created: $STAGING_DIR"

# --------------------------------------------------
# Deployment package checksum validation
# --------------------------------------------------

EXPECTED_PACKAGE_NAME="backend-$COMMIT_SHA.tar.gz"

if [[ "$(basename "$PACKAGE_FILE")" != "$EXPECTED_PACKAGE_NAME" ]]; then
    fail "Package filename does not match the requested commit."
fi

install -m 0600 "$PACKAGE_FILE" \
    "$STAGING_DIR/$EXPECTED_PACKAGE_NAME"

install -m 0600 "$CHECKSUM_FILE" \
    "$STAGING_DIR/backend-package.sha256"

EXPECTED_PACKAGE_HASH="$(
    awk -v name="$EXPECTED_PACKAGE_NAME" \
        'NF == 2 && $2 == name {print $1}' \
        "$STAGING_DIR/backend-package.sha256"
)"

if [[ ! "$EXPECTED_PACKAGE_HASH" =~ ^[a-fA-F0-9]{64}$ ]]; then
    fail "Invalid package checksum."
fi

ACTUAL_PACKAGE_HASH="$(
    sha256sum "$STAGING_DIR/$EXPECTED_PACKAGE_NAME" \
        | awk '{print $1}'
)"

if [[ "${EXPECTED_PACKAGE_HASH,,}" != "$ACTUAL_PACKAGE_HASH" ]]; then
    fail "Deployment package checksum mismatch."
fi

log "Deployment package checksum verified."

# --------------------------------------------------
# Archive content validation
# --------------------------------------------------

PACKAGE_COPY="$STAGING_DIR/$EXPECTED_PACKAGE_NAME"

printf '%s\n' \
    "LoginBus.jar" \
    "backend.sha256" \
    "backend-build-info.txt" \
    "source-commit.txt" \
    | sort > "$STAGING_DIR/expected-files.txt"

tar -tzf "$PACKAGE_COPY" \
    | sort > "$STAGING_DIR/actual-files.txt"

if ! diff -u \
    "$STAGING_DIR/expected-files.txt" \
    "$STAGING_DIR/actual-files.txt"; then

    fail "Unexpected archive contents."
fi

tar -tvzf "$PACKAGE_COPY" \
    > "$STAGING_DIR/archive-details.txt"

if ! awk '
    substr($1, 1, 1) != "-" { invalid = 1 }
    END { exit invalid }
' "$STAGING_DIR/archive-details.txt"; then
    fail "Archive contains non-regular files."
fi

log "Archive contents validated."

# --------------------------------------------------
# Release extraction
# --------------------------------------------------

EXTRACT_DIR="$STAGING_DIR/release"

mkdir -p "$EXTRACT_DIR"

tar -xzf "$PACKAGE_COPY" \
    --no-same-owner \
    --no-same-permissions \
    -C "$EXTRACT_DIR"

log "Deployment package extracted."

# --------------------------------------------------
# Source revision validation
# --------------------------------------------------

ARTIFACT_COMMIT="$(cat "$EXTRACT_DIR/source-commit.txt")"

if [[ "$ARTIFACT_COMMIT" != "$COMMIT_SHA" ]]; then
    fail "Artifact source commit does not match requested release."
fi

log "Artifact source revision verified."

# --------------------------------------------------
# Backend artifact checksum validation
# --------------------------------------------------

EXPECTED_JAR_HASH="$(
    awk 'NF == 2 && $2 == "LoginBus.jar" {print $1}' \
        "$EXTRACT_DIR/backend.sha256"
)"

if [[ ! "$EXPECTED_JAR_HASH" =~ ^[a-fA-F0-9]{64}$ ]]; then
    fail "Invalid backend artifact checksum."
fi

ACTUAL_JAR_HASH="$(
    sha256sum "$EXTRACT_DIR/LoginBus.jar" \
        | awk '{print $1}'
)"

if [[ "${EXPECTED_JAR_HASH,,}" != "$ACTUAL_JAR_HASH" ]]; then
    fail "Backend JAR checksum mismatch."
fi

log "Backend JAR checksum verified."

# --------------------------------------------------
# JAR integrity validation
# --------------------------------------------------

if ! unzip -tq "$EXTRACT_DIR/LoginBus.jar"; then
    fail "Backend JAR integrity validation failed."
fi

log "Backend JAR integrity verified."

# --------------------------------------------------
# Frontend package checksum validation
# --------------------------------------------------

EXPECTED_FRONTEND_PACKAGE_NAME="frontend-$COMMIT_SHA.tar.gz"

if [[ "$(basename "$FRONTEND_PACKAGE_FILE")" != "$EXPECTED_FRONTEND_PACKAGE_NAME" ]]; then
    fail "Frontend package filename does not match the requested commit."
fi

install -m 0600 "$FRONTEND_PACKAGE_FILE" \
    "$STAGING_DIR/$EXPECTED_FRONTEND_PACKAGE_NAME"

install -m 0600 "$FRONTEND_CHECKSUM_FILE" \
    "$STAGING_DIR/frontend-package.sha256"

EXPECTED_FRONTEND_PACKAGE_HASH="$(
    awk -v name="$EXPECTED_FRONTEND_PACKAGE_NAME" \
        'NF == 2 && $2 == name {print $1}' \
        "$STAGING_DIR/frontend-package.sha256"
)"

if [[ ! "$EXPECTED_FRONTEND_PACKAGE_HASH" =~ ^[a-fA-F0-9]{64}$ ]]; then
    fail "Invalid frontend package checksum."
fi

ACTUAL_FRONTEND_PACKAGE_HASH="$(
    sha256sum "$STAGING_DIR/$EXPECTED_FRONTEND_PACKAGE_NAME" \
        | awk '{print $1}'
)"

if [[ "${EXPECTED_FRONTEND_PACKAGE_HASH,,}" != "$ACTUAL_FRONTEND_PACKAGE_HASH" ]]; then
    fail "Frontend package checksum mismatch."
fi

log "Frontend package checksum verified."

# --------------------------------------------------
# Frontend archive content validation
# --------------------------------------------------

FRONTEND_PACKAGE_COPY="$STAGING_DIR/$EXPECTED_FRONTEND_PACKAGE_NAME"

tar -tzf "$FRONTEND_PACKAGE_COPY" \
    > "$STAGING_DIR/frontend-archive-files.txt"

if ! awk '
    $0 == "frontend/" { next }
    $0 == "frontend.sha256" { next }
    $0 == "frontend-build-info.txt" { next }
    $0 == "source-commit.txt" { next }
    $0 ~ /^frontend\/[a-zA-Z0-9_.-]+$/ &&
        $0 != "frontend/.." &&
        $0 != "frontend/." { next }
    { invalid = 1 }
    END { exit invalid }
' "$STAGING_DIR/frontend-archive-files.txt"; then
    fail "Unexpected frontend archive contents."
fi

tar -tvzf "$FRONTEND_PACKAGE_COPY" \
    > "$STAGING_DIR/frontend-archive-details.txt"

if ! awk '
    substr($1, 1, 1) == "-" { next }
    substr($1, 1, 1) == "d" && $NF == "frontend/" { next }
    { invalid = 1 }
    END { exit invalid }
' "$STAGING_DIR/frontend-archive-details.txt"; then
    fail "Frontend archive contains unsupported file types."
fi

if [[ -n "$(sort "$STAGING_DIR/frontend-archive-files.txt" | uniq -d)" ]]; then
    fail "Frontend archive contains duplicate entries."
fi

log "Frontend archive contents validated."

# --------------------------------------------------
# Frontend extraction and source revision validation
# --------------------------------------------------

FRONTEND_EXTRACT_DIR="$STAGING_DIR/frontend-release"

mkdir -p "$FRONTEND_EXTRACT_DIR"

tar -xzf "$FRONTEND_PACKAGE_COPY" \
    --no-same-owner \
    --no-same-permissions \
    -C "$FRONTEND_EXTRACT_DIR"

for required_file in \
    source-commit.txt \
    frontend.sha256 \
    frontend-build-info.txt \
    frontend/index.html; do

    [[ -f "$FRONTEND_EXTRACT_DIR/$required_file" ]] \
        || fail "Required frontend file missing: $required_file"
done

FRONTEND_ARTIFACT_COMMIT="$(
    cat "$FRONTEND_EXTRACT_DIR/source-commit.txt"
)"

if [[ "$FRONTEND_ARTIFACT_COMMIT" != "$COMMIT_SHA" ]]; then
    fail "Frontend source commit does not match requested release."
fi

log "Frontend source revision verified."

# --------------------------------------------------
# Frontend artifact checksum validation
# --------------------------------------------------

if ! awk '
    NF != 2 ||
    length($1) != 64 ||
    $1 !~ /^[a-fA-F0-9]+$/ ||
    $2 !~ /^frontend\/[a-zA-Z0-9_.-]+$/ ||
    $2 == "frontend/.." ||
    $2 == "frontend/." { invalid = 1 }
    END { exit (invalid || NR == 0) }
' "$FRONTEND_EXTRACT_DIR/frontend.sha256"; then
    fail "Invalid frontend checksum manifest."
fi

awk '{print $2}' \
    "$FRONTEND_EXTRACT_DIR/frontend.sha256" \
    | sort > "$STAGING_DIR/frontend-expected-files.txt"

(
    cd "$FRONTEND_EXTRACT_DIR"
    find frontend -type f | sort
) > "$STAGING_DIR/frontend-actual-files.txt"

if ! diff -u \
    "$STAGING_DIR/frontend-expected-files.txt" \
    "$STAGING_DIR/frontend-actual-files.txt"; then

    fail "Frontend files do not match checksum manifest."
fi

if ! (
    cd "$FRONTEND_EXTRACT_DIR"
    sha256sum -c frontend.sha256
); then
    fail "Frontend artifact checksum validation failed."
fi

log "Frontend artifact checksums verified."

# --------------------------------------------------
# Combine backend and frontend artifacts
# --------------------------------------------------

mv -- "$FRONTEND_EXTRACT_DIR/frontend" \
    "$EXTRACT_DIR/frontend"

mv -- "$FRONTEND_EXTRACT_DIR/frontend.sha256" \
    "$EXTRACT_DIR/frontend.sha256"

mv -- "$FRONTEND_EXTRACT_DIR/frontend-build-info.txt" \
    "$EXTRACT_DIR/frontend-build-info.txt"

log "Backend and frontend artifacts combined."

log "All package validation checks passed."

# --------------------------------------------------
# Permanent release creation
# --------------------------------------------------

chown -R root:root "$EXTRACT_DIR"

chmod 0755 "$EXTRACT_DIR"

chmod 0644 \
    "$EXTRACT_DIR/LoginBus.jar" \
    "$EXTRACT_DIR/backend.sha256" \
    "$EXTRACT_DIR/backend-build-info.txt" \
    "$EXTRACT_DIR/source-commit.txt" \
    "$EXTRACT_DIR/frontend.sha256" \
    "$EXTRACT_DIR/frontend-build-info.txt"

find "$EXTRACT_DIR/frontend" -type d \
    -exec chmod 0755 {} +

find "$EXTRACT_DIR/frontend" -type f \
    -exec chmod 0644 {} +

mv -T -- "$EXTRACT_DIR" "$RELEASE_DIR"

log "Permanent release created: $RELEASE_DIR"

if ! sudo -u xulsafe test -r "$RELEASE_DIR/LoginBus.jar"; then
    fail "Application user cannot read the backend JAR."
fi

if sudo -u xulsafe test -w "$RELEASE_DIR/LoginBus.jar"; then
    fail "Application user must not be able to modify the backend JAR."
fi

if sudo -u xulsafe test -w "$RELEASE_DIR"; then
    fail "Application user must not be able to modify the release directory."
fi

if ! sudo -u www-data test -x "$RELEASE_DIR/frontend"; then
    fail "Nginx user cannot access the frontend directory."
fi

if ! sudo -u www-data test -r "$RELEASE_DIR/frontend/index.html"; then
    fail "Nginx user cannot read the frontend index."
fi

if sudo -u www-data test -w "$RELEASE_DIR/frontend"; then
    fail "Nginx user must not be able to modify the frontend directory."
fi

if sudo -u www-data test -w "$RELEASE_DIR/frontend/index.html"; then
    fail "Nginx user must not be able to modify frontend files."
fi

log "Release ownership and permissions validated."

# --------------------------------------------------
# Previous release identification
# --------------------------------------------------

PREVIOUS_RELEASE=""

if [[ -L "$CURRENT_LINK" ]]; then

    PREVIOUS_RELEASE="$(readlink -f "$CURRENT_LINK")" \
        || fail "Unable to resolve current release."

    if [[ ! "$PREVIOUS_RELEASE" =~ ^/opt/xul-safe/releases/[a-f0-9]{40}$ ]]; then
        fail "Current link points outside the expected release structure."
    fi

    [[ -d "$PREVIOUS_RELEASE" ]] \
        || fail "Previous release directory does not exist."

    [[ -f "$PREVIOUS_RELEASE/LoginBus.jar" ]] \
        || fail "Previous release is missing its backend JAR."

    log "Previous release: $PREVIOUS_RELEASE"

elif [[ -e "$CURRENT_LINK" ]]; then

    fail "Current path exists but is not a symbolic link."

else

    log "No previous release found. This is the initial deployment."

fi

# --------------------------------------------------
# Atomic release switching function
# --------------------------------------------------

switch_release() {

    local target_release="$1"
    local temporary_link="$STAGING_DIR/current-next"

    [[ -d "$target_release" ]] || return 1

    [[ -f "$target_release/LoginBus.jar" ]] || return 1

    rm -f -- "$temporary_link" || return 1

    ln -s -- "$target_release" "$temporary_link" \
        || return 1

    mv -Tf -- "$temporary_link" "$CURRENT_LINK" \
        || return 1

    [[ "$(readlink -f "$CURRENT_LINK")" == "$target_release" ]] \
        || return 1

    return 0
}

# --------------------------------------------------
# Application health check
# --------------------------------------------------

check_health() {

    local response_file="$STAGING_DIR/health-response.json"
    local http_status

    systemctl is-active --quiet "$SERVICE_NAME" \
        || return 1

    http_status="$(
        curl --silent \
            --connect-timeout "$HTTP_TIMEOUT" \
            --max-time "$HTTP_TIMEOUT" \
            --output "$response_file" \
            --write-out '%{http_code}' \
            --get \
            --data-urlencode "email=$HEALTH_EMAIL" \
            "$HEALTH_URL"
    )" || return 1

    [[ "$http_status" == "200" ]] \
        || return 1

    grep -Eq '"data"[[:space:]]*:[[:space:]]*false[[:space:]]*[,}]' \
        "$response_file" || return 1

    grep -Eq '"message"[[:space:]]*:[[:space:]]*"Email is available"' \
        "$response_file" || return 1

    return 0
}

# --------------------------------------------------
# Frontend health check
# --------------------------------------------------

check_frontend() {

    local response_file="$STAGING_DIR/frontend-response.html"
    local http_status

    systemctl is-active --quiet nginx \
        || return 1

    http_status="$(
        curl --silent \
            --connect-timeout "$HTTP_TIMEOUT" \
            --max-time "$HTTP_TIMEOUT" \
            --resolve "$FRONTEND_DOMAIN:443:127.0.0.1" \
            --output "$response_file" \
            --write-out '%{http_code}' \
            "$FRONTEND_URL"
    )" || return 1

    [[ "$http_status" == "200" ]] \
        || return 1

    cmp -s \
        "$response_file" \
        "$RELEASE_DIR/frontend/index.html" \
        || return 1

    return 0
}

# --------------------------------------------------
# Application readiness waiting loop
# --------------------------------------------------

wait_for_readiness() {

    local started_at="$SECONDS"
    local consecutive_successes=0
    local attempt=0
    local elapsed

    log "Waiting for application readiness."
    log "Startup timeout: ${STARTUP_TIMEOUT}s"

    while (( SECONDS - started_at < STARTUP_TIMEOUT )); do

        attempt=$((attempt + 1))
        elapsed=$((SECONDS - started_at))

        if check_health; then

            consecutive_successes=$((consecutive_successes + 1))

            log "Health check $attempt passed. Consecutive successes: $consecutive_successes/$REQUIRED_SUCCESSES"

            if (( consecutive_successes >= REQUIRED_SUCCESSES )); then

                elapsed=$((SECONDS - started_at))

                log "Application readiness confirmed after ${elapsed}s."

                return 0
            fi

        else

            consecutive_successes=0

            log "Health check $attempt failed. Elapsed: ${elapsed}s"

        fi

        sleep "$CHECK_INTERVAL"

    done

    log "Application failed to become ready within the startup window."

    return 1
}

# --------------------------------------------------
# Application failure diagnostics
# --------------------------------------------------

collect_diagnostics() {

    log "Collecting application failure diagnostics."

    systemctl status "$SERVICE_NAME" \
        --no-pager --full || true

    journalctl -u "$SERVICE_NAME" \
        -n 100 --no-pager || true

    log "Application diagnostics collected."
}

# --------------------------------------------------
# Automatic deployment recovery
# --------------------------------------------------

recover_deployment() {

    log "Starting automatic deployment recovery."

    collect_diagnostics

    if ! systemctl stop "$SERVICE_NAME"; then

        log "Unable to stop the failed backend service."

        return 1

    fi

    if [[ -n "$PREVIOUS_RELEASE" ]]; then

        log "Restoring previous release: $PREVIOUS_RELEASE"

        if ! switch_release "$PREVIOUS_RELEASE"; then

            log "Failed to restore previous release link."

            return 1

        fi

        systemctl reset-failed "$SERVICE_NAME" || true

        if ! systemctl start "$SERVICE_NAME"; then

            log "Failed to start previous release."

            collect_diagnostics

            return 1

        fi

        if ! wait_for_readiness; then

            log "Previous release failed readiness validation."

            collect_diagnostics

            return 1

        fi

        log "Previous release successfully restored."

    else

        log "No previous release available."

        log "Restoring pre-deployment application state."

        if ! systemctl disable "$SERVICE_NAME"; then

            log "Failed to disable backend service."

            return 1

        fi

        if [[ -L "$CURRENT_LINK" ]]; then

            rm -f -- "$CURRENT_LINK" || return 1

        elif [[ -e "$CURRENT_LINK" ]]; then

            log "Unexpected current path. Manual intervention required."

            return 1

        fi

        systemctl reset-failed "$SERVICE_NAME" || true

        log "Backend stopped and current release link removed."

    fi

    log "Failed release retained at: $RELEASE_DIR"

    log "Automatic recovery completed."

    return 0
}

# --------------------------------------------------
# Deployment failure handler
# --------------------------------------------------

deployment_failed() {

    local reason="$1"

    log "Deployment failed: $reason"

    if recover_deployment; then

        fail "Deployment unsuccessful. Automatic recovery completed."

    else

        fail "Deployment and automatic recovery failed. Manual intervention required."

    fi
}

# --------------------------------------------------
# Deployment execution
# --------------------------------------------------

log "Beginning release activation."

log "Stopping existing backend service."

if ! systemctl stop "$SERVICE_NAME"; then

    deployment_failed "Unable to stop existing backend service."

fi

log "Backend service stopped."

if ! switch_release "$RELEASE_DIR"; then

    deployment_failed "Unable to activate target release."

fi

log "Current release link updated."

systemctl reset-failed "$SERVICE_NAME" || true

log "Starting backend service."

if ! systemctl start "$SERVICE_NAME"; then

    deployment_failed "Backend service startup failed."

fi

log "Backend service startup requested successfully."

if ! wait_for_readiness; then

    deployment_failed "Application readiness validation failed."

fi

log "Enabling backend service at system startup."

if ! systemctl enable "$SERVICE_NAME"; then

    deployment_failed "Unable to enable backend service."

fi

# --------------------------------------------------
# Final deployment validation
# --------------------------------------------------

if [[ "$(readlink -f "$CURRENT_LINK")" != "$RELEASE_DIR" ]]; then

    deployment_failed "Final release link validation failed."

fi

if ! systemctl is-enabled --quiet "$SERVICE_NAME"; then

    deployment_failed "Backend service is not enabled."

fi

if ! check_health; then

    deployment_failed "Final application health check failed."

fi

log "Validating frontend availability through Nginx."

if ! check_frontend; then

    deployment_failed "Frontend HTTP validation failed."

fi

log "Frontend HTTP validation passed."

# --------------------------------------------------
# Deployment completion
# --------------------------------------------------

log "--------------------------------------------------"
log "Deployment completed successfully."
log "Active release: $COMMIT_SHA"
log "Release directory: $RELEASE_DIR"
log "Backend service: $SERVICE_NAME"
log "--------------------------------------------------"

exit 0
