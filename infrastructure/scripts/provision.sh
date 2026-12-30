#!/usr/bin/env bash

set -euo pipefail

echo "========================================"
echo "Xul Safe - Server Provisioning"
echo "========================================"

if [[ $EUID -ne 0 ]]; then
    echo "Error: This script must be run as root."
    exit 1
fi

echo "[INFO] Starting server provisioning..."

echo "[INFO] Updating package index..."
apt-get update

echo "[INFO] Upgrading installed packages..."
DEBIAN_FRONTEND=noninteractive apt-get upgrade -y

echo "[INFO] System update completed."

# Configure swap
echo "[INFO] Configuring swap..."

SWAP_FILE="/swapfile"
SWAP_SIZE="2G"

if [[ ! -f "$SWAP_FILE" ]]; then
    echo "[INFO] Creating swap file..."

    fallocate -l "$SWAP_SIZE" "$SWAP_FILE"
    chmod 600 "$SWAP_FILE"
    mkswap "$SWAP_FILE"
else
    echo "[INFO] Swap file already exists."
fi

if ! swapon --show=NAME --noheadings | grep -Fxq "$SWAP_FILE"; then
    echo "[INFO] Activating swap..."
    swapon "$SWAP_FILE"
else
    echo "[INFO] Swap is already active."
fi

if ! grep -Eq '^/swapfile[[:space:]]' /etc/fstab; then
    echo "[INFO] Configuring persistent swap..."
    echo "$SWAP_FILE none swap sw 0 0" >> /etc/fstab
fi

echo "[INFO] Swap configuration completed."

# Create application service user
echo "[INFO] Configuring application service user..."

APP_USER="xulsafe"
APP_GROUP="xulsafe"

if ! id "$APP_USER" >/dev/null 2>&1; then
    echo "[INFO] Creating application service user..."

    useradd \
        --system \
        --user-group \
        --no-create-home \
        --shell /usr/sbin/nologin \
        "$APP_USER"
else
    echo "[INFO] Application service user already exists."
fi

echo "[INFO] Application service user configuration completed."

# Create application directory structure
echo "[INFO] Configuring application directories..."

APP_DIR="/opt/xul-safe"

mkdir -p "$APP_DIR"/{releases,config,data,scripts}
mkdir -p "$APP_DIR/data"/{uploads,incident-storage}

# Configure ownership
chown root:root "$APP_DIR"
chown root:root "$APP_DIR/releases"
chown root:root "$APP_DIR/scripts"
chown root:"$APP_GROUP" "$APP_DIR/config"
chown -R "$APP_USER:$APP_GROUP" "$APP_DIR/data"

# Configure permissions
chmod 755 "$APP_DIR"
chmod 755 "$APP_DIR/releases"
chmod 755 "$APP_DIR/scripts"
chmod 750 "$APP_DIR/config"
chmod 750 "$APP_DIR/data"
chmod 750 "$APP_DIR/data/uploads"
chmod 750 "$APP_DIR/data/incident-storage"

echo "[INFO] Application directory configuration completed."

# Install Java 21
echo "[INFO] Installing Java 21 runtime..."

DEBIAN_FRONTEND=noninteractive apt-get install -y \
    openjdk-21-jre-headless \
    unzip

echo "[INFO] Verifying Java installation..."
java -version

echo "[INFO] Java installation completed."

# Install PostgreSQL 16
echo "[INFO] Installing PostgreSQL 16..."

DEBIAN_FRONTEND=noninteractive apt-get install -y \
    postgresql-16 \
    postgresql-client-16

echo "[INFO] Enabling PostgreSQL service..."
systemctl enable --now postgresql

echo "[INFO] Verifying PostgreSQL installation..."
psql --version
pg_lsclusters

echo "[INFO] PostgreSQL installation completed."

# Configure PostgreSQL database
echo "[INFO] Configuring PostgreSQL database..."

DB_NAME="xulsafe"
DB_USER="xulsafe_app"
ENV_FILE="$APP_DIR/config/backend.env"

if [[ ! -f "$ENV_FILE" ]]; then
    echo "[ERROR] Backend environment file is missing."
    exit 1
fi

DB_PWD=$(sed -n 's/^DB_PWD=//p' "$ENV_FILE")

if [[ -z "$DB_PWD" ]]; then
    echo "[ERROR] Database password is missing."
    exit 1
fi

# Create database role if it does not exist
if [[ $(sudo -u postgres psql -X -At \
    -d postgres \
    -c "SELECT 1 FROM pg_roles WHERE rolname='$DB_USER';") != "1" ]]; then

    echo "[INFO] Creating database role..."

    sudo -u postgres createuser \
        --no-superuser \
        --no-createdb \
        --no-createrole \
        "$DB_USER"
else
    echo "[INFO] Database role already exists."
fi

# Configure database role password
echo "[INFO] Configuring database authentication..."

printf '%s\n%s\n' "$DB_PWD" "$DB_PWD" | \
    sudo -u postgres psql -X -v ON_ERROR_STOP=1 \
        -d postgres -c "\\password $DB_USER"

# Create application database if it does not exist
if [[ $(sudo -u postgres psql -X -At \
    -d postgres \
    -c "SELECT 1 FROM pg_database WHERE datname='$DB_NAME';") != "1" ]]; then

    echo "[INFO] Creating application database..."

    sudo -u postgres createdb \
        --owner="$DB_USER" \
        "$DB_NAME"
else
    echo "[INFO] Application database already exists."
fi

# Validate application database connectivity
echo "[INFO] Verifying application database connectivity..."

PGPASSWORD="$DB_PWD" psql -X \
    -v ON_ERROR_STOP=1 \
    -P pager=off \
    -h 127.0.0.1 \
    -U "$DB_USER" \
    -d "$DB_NAME" \
    -c "SELECT current_database(), current_user;"

unset DB_PWD

echo "[INFO] PostgreSQL configuration completed."

# Install Nginx and Certbot
echo "[INFO] Installing Nginx and Certbot..."

DEBIAN_FRONTEND=noninteractive apt-get install -y \
    nginx \
    certbot \
    python3-certbot-nginx

echo "[INFO] Enabling Nginx service..."
systemctl enable --now nginx

echo "[INFO] Verifying Nginx installation..."
nginx -v
nginx -t

echo "[INFO] Nginx installation completed."

echo "[INFO] Enabling certificate renewal timer..."

systemctl enable --now certbot.timer

echo "[INFO] Verifying Certbot installation..."

certbot --version


# Configure Nginx and HTTPS
echo "[INFO] Configuring Nginx and HTTPS..."

DOMAIN="test.uniqrwanda.com"
CERTBOT_EMAIL="uniqrwanda@gmail.com"

NGINX_HTTP_SOURCE="/home/ubuntu/xul-safe-nginx.conf"
NGINX_HTTPS_SOURCE="/home/ubuntu/xul-safe-nginx-https.conf"

NGINX_AVAILABLE="/etc/nginx/sites-available/xul-safe.conf"
NGINX_ENABLED="/etc/nginx/sites-enabled/xul-safe.conf"
NGINX_DEFAULT="/etc/nginx/sites-enabled/default"

CERT_DIR="/etc/letsencrypt/live/$DOMAIN"

# Validate configuration sources
for CONFIG_FILE in "$NGINX_HTTP_SOURCE" "$NGINX_HTTPS_SOURCE"; do
    if [[ ! -f "$CONFIG_FILE" ]]; then
        echo "[ERROR] Missing configuration: $CONFIG_FILE"
        exit 1
    fi
done

# Safely install and validate an Nginx configuration
apply_nginx_config() {
    local source="$1"
    local backup_dir

    backup_dir=$(mktemp -d)

    if [[ -e "$NGINX_AVAILABLE" ]]; then
        cp -a "$NGINX_AVAILABLE" "$backup_dir/available"
    fi

    if [[ -e "$NGINX_ENABLED" || -L "$NGINX_ENABLED" ]]; then
        cp -a "$NGINX_ENABLED" "$backup_dir/enabled"
    fi

    if [[ -e "$NGINX_DEFAULT" || -L "$NGINX_DEFAULT" ]]; then
        cp -a "$NGINX_DEFAULT" "$backup_dir/default"
    fi

    if install -o root -g root -m 644 \
        "$source" "$NGINX_AVAILABLE" &&
        ln -sfn "$NGINX_AVAILABLE" "$NGINX_ENABLED" &&
        rm -f "$NGINX_DEFAULT" &&
        nginx -t &&
        systemctl reload nginx; then

        rm -rf "$backup_dir"
        return 0
    fi

    echo "[ERROR] Nginx configuration failed. Restoring previous configuration..."

    rm -f "$NGINX_AVAILABLE" "$NGINX_ENABLED" "$NGINX_DEFAULT"

    if [[ -e "$backup_dir/available" ]]; then
        cp -a "$backup_dir/available" "$NGINX_AVAILABLE"
    fi

    if [[ -e "$backup_dir/enabled" || -L "$backup_dir/enabled" ]]; then
        cp -a "$backup_dir/enabled" "$NGINX_ENABLED"
    fi

    if [[ -e "$backup_dir/default" || -L "$backup_dir/default" ]]; then
        cp -a "$backup_dir/default" "$NGINX_DEFAULT"
    fi

    nginx -t && systemctl reload nginx

    rm -rf "$backup_dir"

    return 1
}

# Obtain certificate only when necessary
if [[ -s "$CERT_DIR/fullchain.pem" && -s "$CERT_DIR/privkey.pem" ]]; then

    echo "[INFO] Existing TLS certificate found."

elif [[ -e "$CERT_DIR" || -L "$CERT_DIR" ]]; then

    echo "[ERROR] Incomplete certificate directory detected."
    echo "[ERROR] Inspect the existing certificate before continuing."
    exit 1

else

    echo "[INFO] No existing TLS certificate found."
    echo "[INFO] Installing initial HTTP configuration..."

    apply_nginx_config "$NGINX_HTTP_SOURCE"

    echo "[INFO] Requesting Let's Encrypt certificate..."

    certbot --nginx \
        --non-interactive \
        --agree-tos \
        --no-eff-email \
        --email "$CERTBOT_EMAIL" \
        --cert-name "$DOMAIN" \
        -d "$DOMAIN" \
        --redirect \
        --keep-until-expiring
fi

# Install final HTTPS configuration
echo "[INFO] Installing HTTPS configuration..."

apply_nginx_config "$NGINX_HTTPS_SOURCE"

echo "[INFO] Checking certificate renewal..."

certbot renew --cert-name "$DOMAIN"

echo "[INFO] Verifying TLS certificate..."

openssl x509 \
    -in "$CERT_DIR/fullchain.pem" \
    -noout \
    -subject \
    -issuer \
    -dates

echo "[INFO] Nginx and HTTPS configuration completed."


# Configure Spring Boot systemd service
echo "[INFO] Configuring Spring Boot service..."

SERVICE_SOURCE="/home/ubuntu/xul-safe-backend.service"
SERVICE_DEST="/etc/systemd/system/xul-safe-backend.service"

if [[ ! -f "$SERVICE_SOURCE" ]]; then
    echo "[ERROR] Backend service file is missing."
    exit 1
fi

echo "[INFO] Installing backend service configuration..."

install -o root -g root -m 644 \
    "$SERVICE_SOURCE" \
    "$SERVICE_DEST"

echo "[INFO] Reloading systemd configuration..."

systemctl daemon-reload

echo "[INFO] Spring Boot service configuration completed."

# Configure backend environment variables
echo "[INFO] Configuring backend environment variables..."

ENV_FILE="$APP_DIR/config/backend.env"
DOTENV_FILE="$APP_DIR/data/.env"

if [[ ! -f "$ENV_FILE" ]]; then
    echo "[ERROR] Backend environment file is missing."
    exit 1
fi

# Generate persistent JWT signing secret
if ! grep -q '^JWT_SECRET=' "$ENV_FILE"; then
    echo "[INFO] Generating JWT signing secret..."

    JWT_SECRET=$(openssl rand -hex 64)

    printf 'JWT_SECRET=%s\n' "$JWT_SECRET" >> "$ENV_FILE"

    unset JWT_SECRET
else
    echo "[INFO] JWT signing secret already exists."
fi

# Configure JWT issuer
if ! grep -q '^JWT_ISSUER=' "$ENV_FILE"; then
    echo "[INFO] Configuring JWT issuer..."

    printf 'JWT_ISSUER=xul-safe-test\n' >> "$ENV_FILE"
else
    echo "[INFO] JWT issuer already exists."
fi

# Configure reverse proxy and SMTP defaults
echo "[INFO] Configuring reverse proxy and SMTP..."

ensure_env_default() {
    local key="$1"
    local value="$2"

    if ! grep -q "^${key}=" "$ENV_FILE"; then
        printf '\n%s=%s\n' "$key" "$value" >> "$ENV_FILE"
        echo "[INFO] Configured $key."
    else
        echo "[INFO] $key already configured."
    fi
}

ensure_env_default SERVER_FORWARD_HEADERS_STRATEGY framework

ensure_env_default MAIL_HOST smtp.gmail.com
ensure_env_default MAIL_PORT 465
ensure_env_default MAIL_SSL true
ensure_env_default MAIL_STARTTLS false
ensure_env_default MAIL_USERNAME uniqrwanda@gmail.com
ensure_env_default MAIL_FROM ""

if ! grep -q '^MAIL_PASSWORD=.' "$ENV_FILE"; then
    echo "[WARNING] SMTP app password is missing."
    echo "[WARNING] Configure MAIL_PASSWORD before deploying the application."
else
    echo "[INFO] SMTP app password already configured."
fi

echo "[INFO] Reverse proxy and SMTP configuration completed."



# Protect backend environment file
chown root:root "$ENV_FILE"
chmod 600 "$ENV_FILE"

# Create dotenv compatibility file
if [[ ! -e "$DOTENV_FILE" ]]; then
    echo "[INFO] Creating dotenv compatibility file..."

    install -o root -g "$APP_GROUP" -m 640 \
        /dev/null "$DOTENV_FILE"
else
    echo "[INFO] Dotenv compatibility file already exists."
fi

echo "[INFO] Backend environment configuration completed."
