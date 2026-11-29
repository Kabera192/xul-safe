
#!/usr/bin/env bash

set -euo pipefail

# Require administrative privileges
if [[ $EUID -ne 0 ]]; then
    echo "[ERROR] This script must be run as root."
    exit 1
fi

# Resolve paths relative to the script location
SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
ADMIN_KEYS_DIR="$SCRIPT_DIR/../config/ssh/admins"

echo "[INFO] Starting administrator provisioning..."

if [[ ! -d "$ADMIN_KEYS_DIR" ]]; then
    echo "[ERROR] Administrator public key directory not found."
    exit 1
fi

# Collect administrator public key files
shopt -s nullglob
KEY_FILES=("$ADMIN_KEYS_DIR"/*.pub)

if [[ ${#KEY_FILES[@]} -eq 0 ]]; then
    echo "[ERROR] No administrator public keys found."
    exit 1
fi

# Validate all inputs before making changes
for KEY_FILE in "${KEY_FILES[@]}"; do
    USERNAME="$(basename "$KEY_FILE" .pub)"

    if [[ ! "$USERNAME" =~ ^[a-z][a-z0-9_-]{0,30}$ ]]; then
        echo "[ERROR] Invalid username: $USERNAME"
        exit 1
    fi

    case "$USERNAME" in
        root|ubuntu|xulsafe|postgres|www-data)
            echo "[ERROR] Reserved username: $USERNAME"
            exit 1
            ;;
    esac

    if ! ssh-keygen -lf "$KEY_FILE" >/dev/null; then
        echo "[ERROR] Invalid public key: $KEY_FILE"
        exit 1
    fi

    if id "$USERNAME" >/dev/null 2>&1; then
        USER_ID="$(id -u "$USERNAME")"
        HOME_DIR="$(getent passwd "$USERNAME" | cut -d: -f6)"

        if [[ "$USER_ID" -lt 1000 || "$HOME_DIR" != "/home/$USERNAME" ]]; then
            echo "[ERROR] Existing account is not a standard user: $USERNAME"
            exit 1
        fi
    fi
done

# Provision each administrator
for KEY_FILE in "${KEY_FILES[@]}"; do
    USERNAME="$(basename "$KEY_FILE" .pub)"

    echo "[INFO] Configuring administrator: $USERNAME"

    # Create the account if necessary
    if ! id "$USERNAME" >/dev/null 2>&1; then
        adduser --disabled-password --gecos "" "$USERNAME"
        echo "[INFO] Account created."
    else
        echo "[INFO] Account already exists."
    fi

    USER_GROUP="$(id -gn "$USERNAME")"
    HOME_DIR="$(getent passwd "$USERNAME" | cut -d: -f6)"

    # Grant sudo group membership
    usermod -aG sudo "$USERNAME"

    # Configure passwordless sudo
    SUDOERS_FILE="/etc/sudoers.d/90-$USERNAME"
    TEMP_SUDOERS="$(mktemp)"

    printf '%s ALL=(ALL:ALL) NOPASSWD: ALL\n' \
        "$USERNAME" > "$TEMP_SUDOERS"

    if ! visudo -cf "$TEMP_SUDOERS"; then
        rm -f "$TEMP_SUDOERS"
        echo "[ERROR] Invalid sudoers configuration."
        exit 1
    fi

    install -o root -g root -m 440 \
        "$TEMP_SUDOERS" "$SUDOERS_FILE"

    rm -f "$TEMP_SUDOERS"

    # Configure SSH directory
    install -d -m 700 \
        -o "$USERNAME" \
        -g "$USER_GROUP" \
        "$HOME_DIR/.ssh"

    # Install the approved public key
    install -m 600 \
        -o "$USERNAME" \
        -g "$USER_GROUP" \
        "$KEY_FILE" \
        "$HOME_DIR/.ssh/authorized_keys"

    # Validate administrative privileges
    if [[ "$(sudo -u "$USERNAME" sudo -n whoami)" != "root" ]]; then
        echo "[ERROR] Administrative access validation failed."
        exit 1
    fi

    echo "[SUCCESS] Administrator $USERNAME configured."
done

# Validate the complete sudoers configuration
visudo -c

echo "[SUCCESS] Administrator provisioning completed."

