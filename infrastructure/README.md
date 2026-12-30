# Xul Safe — Test Infrastructure

## 1. Overview

This directory contains the Infrastructure as Code (IaC), server configuration and provisioning scripts for the Xul Safe testing environment.

The infrastructure is managed using Terraform, while server provisioning and configuration are automated using Bash.

The current environment uses a native deployment architecture without Docker or Kubernetes.

## 2. Infrastructure specifications

| Component | Configuration |
|---|---|
| Cloud provider | AWS |
| Environment | Testing |
| AWS account ID | 427317381341 |
| AWS region | eu-north-1 (Stockholm) |
| Instance type | t3.small |
| Operating system | Ubuntu Server 24.04 LTS |
| CPU | 2 vCPUs |
| RAM | 2 GiB |
| Storage | 20 GiB encrypted gp3 |
| Swap | 2 GiB |
| Public IP | 13.51.230.14 (Elastic IP) |
| Private IP | 10.0.1.135 |
| VPC CIDR | 10.0.0.0/16 |
| Subnet CIDR | 10.0.1.0/24 |
| Java runtime | OpenJDK 21 |
| Database | PostgreSQL 16 |
| Web server | Nginx |
| Test domain | test.uniqrwanda.com |
| DNS provider | Cloudflare (DNS only) |
| TLS certificate authority | Let's Encrypt |
| Certificate management | Certbot |
| Certificate renewal | Automated through systemd timer |
| Public application protocol | HTTPS |
| Service management | systemd |
| Terraform provider | hashicorp/aws 6.74.0 |

## 3. Repository structure

```text
infrastructure/
├── terraform-bootstrap/
│   ├── backend.tf
│   ├── providers.tf
│   ├── storage.tf
│   ├── outputs.tf
│   └── .terraform.lock.hcl
├── terraform/
│   ├── backend.tf
│   ├── providers.tf
│   ├── identity.tf
│   ├── network.tf
│   ├── security.tf
│   ├── ssh.tf
│   ├── compute.tf
│   ├── eip.tf
│   ├── outputs.tf
│   └── .terraform.lock.hcl
├── config/
│   ├── nginx.conf
│   ├── nginx-https.conf
│   ├── xul-safe-backend.service
│   └── ssh/
│       ├── initial-admin.pub
│       └── admins/
│           └── clapton.pub
├── scripts/
│   ├── provision.sh
│   ├── provision-admins.sh
│   └── deploy.sh
└── README.md
```

### terraform-bootstrap

Manages the S3 bucket responsible for storing Terraform state.

### terraform

Manages the application infrastructure, including the EC2 instance, networking, security groups, SSH key pair and Elastic IP.

### config

Contains server configuration files and administrator SSH public keys.

- `nginx.conf`: Initial HTTP configuration used during certificate issuance.
- `nginx-https.conf`: Final HTTPS configuration, including HTTP-to-HTTPS redirection.
- `xul-safe-backend.service`: Spring Boot systemd service configuration.
- `ssh/`: Authorized administrator public keys.

Infrastructure-related Git exclusion rules are maintained in the repository root `.gitignore`.

### scripts

Contains Bash scripts responsible for provisioning, configuring and deploying applications on the server.

- `provision.sh`: Installs and configures server packages, application services, database access and HTTPS.
- `provision-admins.sh`: Provisions individual administrator accounts and SSH access.
- `deploy.sh`: Validates application packages, creates versioned releases, activates deployments and performs automatic recovery when deployment validation fails.

## 4. Infrastructure architecture

```text
               Parents / Drivers / Admin
                          |
                 test.uniqrwanda.com
                          |
                 DNS resolution to EIP
                          |
                     Elastic IP
                          |
                   Security Group
                          |
                 EC2 - Ubuntu 24.04
                          |
                   Nginx :80/:443
                     /         \
              Angular UI     Spring Boot
                             127.0.0.1:8080
                                   |
                               PostgreSQL
                             127.0.0.1:5432
```

Cloudflare provides DNS resolution only. Application traffic is sent directly to the EC2 instance without passing through a Cloudflare proxy.

The backend and database ports are not exposed directly to the internet.

Nginx serves the Angular frontend and acts as a reverse proxy for backend API requests and uploaded files.

HTTPS is terminated directly on Nginx using a publicly trusted Let's Encrypt certificate.

HTTP requests to the test domain are automatically redirected to HTTPS.

Certificate issuance and renewal are managed by Certbot.

## 5. Terraform state management

Terraform state is stored remotely in AWS S3.

| Property | Value |
|---|---|
| Bucket | xul-safe-terraform-state-427317381341 |
| Region | eu-north-1 |
| Bootstrap state | bootstrap/terraform.tfstate |
| Application infrastructure state | test/terraform.tfstate |
| Encryption | SSE-S3 (AES256) |
| Versioning | Enabled |
| Public access | Blocked |
| State locking | Native S3 locking |

Both Terraform configurations have independent state files and locks.

The state bucket is managed separately from the application infrastructure to prevent application infrastructure destruction from also destroying its state storage.

Terraform state files must not be committed to Git.

## 6. Prerequisites

Engineers managing the infrastructure require:

- Git
- Terraform 1.10 or later
- AWS access to the Xul Safe project account
- Appropriate EC2 and S3 permissions
- An authorized SSH key for server access

AWS credentials and SSH private keys must not be shared between engineers.

## 7. AWS authentication

Each engineer must authenticate using their own AWS IAM identity or authorized role.

When using a locally configured AWS profile:

```bash
export AWS_PROFILE=<your-aws-profile>
```

The Terraform configurations restrict operations to AWS account `427317381341` to prevent accidental deployment into another account.

## 8. Managing the infrastructure

Navigate to the main Terraform directory:

```bash
cd infrastructure/terraform
```

Initialize Terraform:

```bash
terraform init
```

Validate the configuration:

```bash
terraform validate
```

Review the current infrastructure and proposed changes:

```bash
terraform plan
```

For approved infrastructure changes, generate a saved execution plan:

```bash
terraform plan -out=xul-safe.tfplan
```

Review the saved plan:

```bash
terraform show xul-safe.tfplan
```

Apply the approved plan:

```bash
terraform apply xul-safe.tfplan
```

Retrieve infrastructure outputs:

```bash
terraform output
```

Do not apply unreviewed infrastructure changes.

The infrastructure already exists. New engineers should initialize the existing S3 backend rather than create a new state or repeat the bootstrap deployment.

## 9. Server access

The server is accessible through SSH using its Elastic IP.

```bash
ssh -i ~/.ssh/<your-private-key> <username>@13.51.230.14
```

Each engineer should have an individually authorized SSH key and Linux account.

Additional team accounts are provisioned by an existing server administrator.

SSH password authentication is disabled.

### Administrator provisioning

Individual administrator accounts are managed using:

`scripts/provision-admins.sh`

Administrator public keys are stored under:

`config/ssh/admins/`

Each public key filename corresponds to the administrator's Linux username.

Currently configured administrators:

| Username | Access level | Authentication |
|---|---|---|
| ubuntu | Initial administrator | SSH public key |
| clapton | Infrastructure administrator | SSH public key |

The initial `ubuntu` account is managed separately through the EC2 key pair configuration.

To provision an additional administrator:

1. Request the administrator's SSH public key.
2. Add the public key to `config/ssh/admins/<username>.pub`.
3. Submit the change for review and approval.
4. Transfer the provisioning script and administrator public keys to the server, preserving their relative directory structure.
5. Execute the script with root privileges.

```bash
sudo bash ~/admin-provisioning/scripts/provision-admins.sh
```

The script creates missing administrator accounts, configures SSH authentication, grants passwordless sudo privileges and validates the resulting sudoers configuration.

Repeated execution against an existing administrator account has been successfully tested.

### Limitations

- All managed administrators receive unrestricted sudo privileges.
- The script replaces the managed account's authorized_keys file with the public key configuration stored in Git.
- Removing a public key from the repository does not automatically revoke an existing administrator's access.
- Administrator provisioning must be executed separately from the main server provisioning script.
- Fresh account creation through the automated script has not yet been tested.

## 10. Server directory structure

```text
/opt/xul-safe/
├── releases/
│   └── <commit-sha>/
│       ├── LoginBus.jar
│       ├── backend.sha256
│       ├── backend-build-info.txt
│       ├── source-commit.txt
│       ├── frontend.sha256
│       ├── frontend-build-info.txt
│       └── frontend/
│           ├── index.html
│           └── ... static application files
├── current -> releases/<commit-sha>
├── config/
│   └── backend.env
├── data/
│   ├── .env
│   ├── uploads/
│   └── incident-storage/
└── scripts/
    └── deploy.sh
```

Application releases are stored in separate versioned directories identified by their full Git commit SHA.

Combined releases contain both the Spring Boot backend and the compiled Angular frontend built from the same source revision.

The `current` symbolic link identifies the active application release. Deployment and automatic recovery operate by switching this link between versioned release directories.

The initial backend-only release does not contain frontend artifacts.

Release files are owned by root and cannot be modified by application service accounts.

Persistent application data is stored separately from application releases and is not replaced during deployment.

The backend runs under the dedicated `xulsafe` system account.

Nginx serves frontend static files using the `www-data` account.

## 11. Server provisioning

The `scripts/provision.sh` script is responsible for:

- Updating Ubuntu packages.
- Configuring persistent swap.
- Creating the application service account.
- Creating application directories and permissions.
- Installing Java 21 and unzip.
- Installing PostgreSQL 16.
- Creating and configuring the application database and database role.
- Installing Nginx and Certbot.
- Obtaining or reusing the TLS certificate.
- Configuring HTTPS and HTTP-to-HTTPS redirection.
- Enabling automatic certificate renewal.
- Installing the backend systemd service.
- Configuring backend environment variables.
- Configuring SMTP defaults.
- Configuring Spring Boot forwarded-header processing.
- Configuring trusted Nginx reverse proxy headers.

### Provisioning prerequisites

Before executing the provisioning script:

- The AWS infrastructure must already exist.
- SSH access to the server must be available.
- The backend environment file must exist with valid database credentials.
- The test domain must resolve to the server's Elastic IP.
- Ports 80 and 443 must be publicly accessible.
- The required configuration files must be transferred to the server.

### Transferring provisioning files

From the infrastructure directory, using the initial administrator account:

```bash
scp -i ~/.ssh/<your-private-key> \
scripts/provision.sh \
ubuntu@13.51.230.14:/home/ubuntu/provision.sh

scp -i ~/.ssh/<your-private-key> \
config/nginx.conf \
ubuntu@13.51.230.14:/home/ubuntu/xul-safe-nginx.conf

scp -i ~/.ssh/<your-private-key> \
config/nginx-https.conf \
ubuntu@13.51.230.14:/home/ubuntu/xul-safe-nginx-https.conf

scp -i ~/.ssh/<your-private-key> \
config/xul-safe-backend.service \
ubuntu@13.51.230.14:/home/ubuntu/xul-safe-backend.service
```

### Executing provisioning

On the application server:

```bash
bash -n ~/provision.sh

sudo bash ~/provision.sh
```

The script must be executed with root privileges.

### Repeatability

Repeated provisioning against the existing test environment has been successfully validated.

The validation confirmed that:

- Existing swap configuration was retained.
- Existing application accounts and directories were retained.
- Existing database and database role were retained.
- Database authentication remained functional.
- The existing TLS certificate was reused.
- The JWT signing secret remained unchanged.
- The repository-managed Nginx configuration was successfully installed.
- HTTPS remained accessible after provisioning.
- Certificate renewal simulation succeeded.

The provisioning script also preserves existing SMTP and forwarded-header
environment variables, adding default values only when the corresponding
variables are missing.

SMTP credentials are configured manually and are not generated or
overwritten during provisioning.

The script includes Nginx configuration backup and restoration logic in case configuration validation or reload fails.

### Server persistence validation

The server has been successfully rebooted and validated without
rerunning the provisioning script or manually starting services.

Post-reboot validation confirmed:

- Automatic SSH availability.
- Persistent swap configuration.
- Automatic PostgreSQL startup.
- Successful application database authentication.
- Automatic Nginx startup.
- Public HTTP and HTTPS accessibility.
- HTTP-to-HTTPS redirection.
- Automatic certificate renewal timer recovery.
- Unchanged backend environment and service configuration.
- Unchanged Nginx configuration and TLS certificate.
- Java runtime availability.
- No failed systemd units.

A full EC2 stop/start cycle remains to be validated.

### Limitations

- DNS configuration is currently managed manually outside Terraform.
- The domain and certificate registration email are specific to the test environment.
- Database credentials must be configured before provisioning.
- Repeated execution may upgrade installed system packages.
- Database authentication is reapplied during provisioning.
- Fresh-server automated certificate issuance has not yet been independently validated.
- Nginx configuration rollback has not yet been tested through an intentional failure.
- The SMTP app password must be configured manually before email delivery can function.
- SMTP configuration presence is checked during provisioning, but email delivery is not validated by the provisioning script.
- Updated SMTP and forwarded-header provisioning repeatability remains to be validated.

Provisioning should not be rerun on an active environment without reviewing the script and its potential impact.

## 12. Database configuration

| Property | Value |
|---|---|
| Database engine | PostgreSQL 16 |
| Host | 127.0.0.1 |
| Port | 5432 |
| Database | xulsafe |
| Application role | xulsafe_app |

The application database password is stored in:

```text
/opt/xul-safe/config/backend.env
```

Authorized server administrators can access the PostgreSQL console using:

```bash
sudo -u postgres psql
```

To connect directly to the application database:

```bash
sudo -u postgres psql -d xulsafe
```

Database credentials must not be committed to Git.

## 13. Application environment variables

Backend environment variables are stored in:

```text
/opt/xul-safe/config/backend.env
```

The file is owned by root and has permission mode `600`.

| Variable | Purpose | Test environment value |
|---|---|---|
| DB_URL | PostgreSQL JDBC connection URL | jdbc:postgresql://127.0.0.1:5432/xulsafe |
| DB_USER | Database application role | xulsafe_app |
| DB_PWD | Database password | Manually configured |
| JWT_SECRET | JWT signing secret | Generated during provisioning |
| JWT_ISSUER | JWT token issuer | xul-safe-test |
| SERVER_FORWARD_HEADERS_STRATEGY | Spring Boot forwarded-header processing | framework |
| MAIL_HOST | SMTP server hostname | smtp.gmail.com |
| MAIL_PORT | SMTP server port | 465 |
| MAIL_SSL | Enable implicit SMTP TLS | true |
| MAIL_STARTTLS | Enable SMTP STARTTLS | false |
| MAIL_USERNAME | SMTP authentication account | uniqrwanda@gmail.com |
| MAIL_PASSWORD | SMTP authentication password | Manually configured Google app password |
| MAIL_FROM | Optional sender address override | Empty |

The JWT signing secret is generated during provisioning and preserved across subsequent provisioning runs.

SMTP and forwarded-header defaults are added during provisioning only when the corresponding environment variables are missing. Existing values are preserved.

### SMTP credential configuration

The SMTP app password must be generated through the company Google account and configured directly on the application server.

Edit the backend environment file:

```bash
sudo nano /opt/xul-safe/config/backend.env
```

Configure the following variable using the generated Google app password:

```text
MAIL_PASSWORD=<google-app-password>
```

When `MAIL_FROM` is empty, the application uses the configured SMTP username as the sender address.

Database passwords, JWT signing secrets and SMTP app passwords must never be committed to the repository.

If the backend is already running, restart the service after modifying its environment variables:

```bash
sudo systemctl restart xul-safe-backend
sudo systemctl status xul-safe-backend
```

Validate SMTP functionality by requesting an OTP through the application and confirming successful email delivery.

An empty `.env` file is maintained in the backend working directory for compatibility with the application's dotenv initialization.

## 14. Service management

### Nginx

```bash
sudo systemctl status nginx
sudo nginx -t
sudo systemctl reload nginx
```

Logs:

```bash
sudo tail -f /var/log/nginx/xul-safe-access.log
sudo tail -f /var/log/nginx/xul-safe-error.log
```

#### Reverse proxy and forwarded headers

Nginx terminates HTTPS connections and forwards application requests to the Spring Boot backend listening on `127.0.0.1:8080`.

Spring Boot uses `SERVER_FORWARD_HEADERS_STRATEGY=framework` to recognize the original request protocol and public address. This ensures that HTTPS requests remain correctly identified after being forwarded internally over HTTP.

The repository-managed Nginx configurations define the following forwarded-header policy for both `/api/v1/` and `/uploads/`:

| Header | Configured value |
|---|---|
| X-Real-IP | $remote_addr |
| X-Forwarded-For | $remote_addr |
| X-Forwarded-Proto | $scheme |
| X-Forwarded-Host | test.uniqrwanda.com |
| X-Forwarded-Port | $server_port |
| Forwarded | Removed |
| X-Forwarded-Prefix | Removed |
| X-Forwarded-Ssl | Removed |

Client-supplied values for these forwarded headers are overwritten or removed before requests are passed to the backend.

This configuration assumes that Nginx receives client traffic directly and that Cloudflare operates in DNS-only mode.

The forwarded-header configuration must be reviewed if a load balancer, CDN or additional reverse proxy is introduced.

### HTTPS and certificate management

| Property | Value |
|---|---|
| Domain | test.uniqrwanda.com |
| Certificate authority | Let's Encrypt |
| Certificate manager | Certbot |
| Certificate type | ECDSA |
| Renewal mechanism | certbot.timer |

The DNS record is configured in Cloudflare:

| Type | Name | Target | Proxy status |
|---|---|---|---|
| A | test | 13.51.230.14 | DNS only |

The certificate and private key are stored under:

```text
/etc/letsencrypt/live/test.uniqrwanda.com/
├── fullchain.pem
└── privkey.pem
```

Certificate private keys must not be copied into the application repository.

Inspect the installed certificate:

```bash
sudo certbot certificates
```

Check automatic renewal:

```bash
systemctl status certbot.timer
systemctl list-timers certbot.timer
```

Simulate certificate renewal:

```bash
sudo certbot renew --dry-run
```

Check for certificates requiring renewal:

```bash
sudo certbot renew
```

Validate public HTTP and HTTPS accessibility:

```bash
curl -I http://test.uniqrwanda.com
curl -I https://test.uniqrwanda.com
```

HTTP requests should return a 301 redirect to HTTPS.

An HTTPS response of 404 at the root URL is expected when the active release does not contain frontend artifacts.

Once a combined application release is deployed, the root URL should return HTTP 200 and serve the Angular application.

Certificate renewal simulation has been successfully validated using the repository-managed HTTPS configuration.

Certbot logs are available at:

```text
/var/log/letsencrypt/letsencrypt.log
```

### PostgreSQL

```bash
sudo systemctl status postgresql
sudo pg_lsclusters
```

Logs:

```bash
sudo journalctl -u postgresql@16-main -f
```

### Spring Boot backend

Service name:

```text
xul-safe-backend
```

Management commands:

```bash
sudo systemctl status xul-safe-backend
sudo systemctl start xul-safe-backend
sudo systemctl stop xul-safe-backend
sudo systemctl restart xul-safe-backend
```

Logs:

```bash
sudo journalctl -u xul-safe-backend -f
```

The backend service has been successfully deployed, started and enabled at system startup.

The backend listens on port 8080 through the local loopback interface. External API requests are handled through the Nginx HTTPS reverse proxy.

Validate backend availability locally:

```bash
curl -fsS \
    'http://127.0.0.1:8080/api/v1/auth/check-email?email=deployment-check@example.invalid'
```

Validate backend availability through the public HTTPS endpoint:

```bash
curl -fsS \
    'https://test.uniqrwanda.com/api/v1/auth/check-email?email=deployment-check@example.invalid'
```

Expected response:

```json
{"message":"Email is available","data":false}
```

This endpoint provides a read-only application and database connectivity check.

Application deployments should be performed using the deployment script rather than manually replacing application artifacts.

## 15. Resource monitoring

Memory and swap:

```bash
free -h
swapon --show
```

Disk utilization:

```bash
df -h
```

System load:

```bash
uptime
top
```

Listening ports:

```bash
sudo ss -tulpn
```

## 16. Cost management

The EC2 instance may be stopped when the testing environment is not required.

Stopping the instance preserves the attached EBS volume and Elastic IP.

Storage and public IPv4 charges may continue while the instance is stopped.

Do not destroy the infrastructure solely to reduce temporary compute costs.

The instance uses standard CPU credits to prevent additional surplus CPU credit charges.

Automatic certificate renewal cannot execute while the EC2 instance is stopped.

The certificate renewal timer is persistent and resumes its scheduling when the instance starts again.

Following an extended shutdown, administrators should verify certificate validity and check whether renewal is required:

```bash
sudo certbot certificates
sudo certbot renew
```

The server must be running and publicly accessible for HTTP-based certificate renewal to succeed.

## 17. Change management

- Infrastructure changes must be submitted through pull requests.
- Changes must be reviewed and approved before being applied.
- Application deployments must use approved versions from the main branch.
- Backend and frontend artifacts must originate from the same approved Git commit.
- Application packages must pass checksum and source revision validation before deployment.
- Existing release artifacts must not be modified in place.
- Deployment failures must be investigated before retrying or removing failed releases.
- Terraform plans must be reviewed before execution.
- Manual infrastructure changes should be avoided.
- Secrets, private keys, Terraform state and saved execution plans must not be committed.

## 18. Current implementation status

| Component | Status |
|---|---|
| AWS account and authentication | Completed |
| Terraform remote state | Completed |
| VPC and networking | Completed |
| Security groups | Completed |
| EC2 and Elastic IP | Completed |
| Individual administrator SSH access | Completed |
| Automated administrator provisioning | Completed |
| Ubuntu package configuration | Completed |
| Persistent swap configuration | Completed |
| Application service account | Completed |
| Application directory structure | Completed |
| Java 21 runtime | Completed |
| PostgreSQL 16 installation | Completed |
| Database and application role | Completed |
| Nginx installation | Completed |
| DNS configuration | Completed |
| HTTPS configuration | Completed |
| Automated certificate management | Completed |
| Certificate renewal simulation | Passed |
| Backend systemd configuration | Completed |
| Backend environment configuration | Completed |
| Existing-server provisioning repeatability | Passed |
| Server reboot and persistence validation | Passed |
| Build environment preparation | Completed |
| Backend build and automated tests | Passed |
| Angular production build | Passed |
| Application package preparation | Completed |
| Backend-only deployment automation | Passed |
| Combined deployment automation | Passed |
| Negative deployment validation | Passed |
| Automatic deployment recovery | Implemented, pending runtime validation |
| Standalone manual rollback automation | Pending |
| Initial backend deployment | Completed |
| Combined backend and frontend deployment | Completed |
| Initial application administrator setup | Completed |
| SMTP configuration | Completed |
| End-to-end application validation | Partially validated |
| SMTP email delivery | Passed |
| Spring Boot forwarded-header configuration | Operational |
| SMTP provisioning automation | Implemented, pending runtime validation |
| Nginx forwarded-header sanitization | Deployed, HTTPS regression tests passed |

The infrastructure is operational and publicly accessible through HTTPS.

The combined backend and frontend release has been successfully deployed using artifacts built from the same approved source revision.

The initial administrator account has been created, and mobile application connectivity to the public HTTPS endpoint has been validated.

SMTP has been configured using the company Google account, and OTP email delivery has been successfully validated.

Spring Boot forwarded-header processing is operational and resolves the reverse proxy protocol recognition issue encountered during application login.

Nginx forwarded-header sanitization has been deployed and validated through
public HTTPS accessibility, API connectivity, same-origin request handling
and spoofed forwarded-header regression tests.

SMTP provisioning automation has passed syntax validation, but its
repeatability has not been independently tested.

Initial application testing and school pilot activities have taken place. Full end-to-end application validation remains pending.


## 19. Application deployment and recovery

Application deployment uses versioned releases and a symbolic link to identify the active release.

The deployment mechanism supports the Spring Boot backend and Angular frontend without requiring Docker, Kubernetes or application build tools on the application server.

### Deployment prerequisites

- Application source revision approved and merged into the main branch.
- Application packages built in a separate build environment.
- Backend automated tests completed successfully.
- Angular production build completed successfully.
- Backend and frontend packages generated from the same Git commit.
- Application server provisioned successfully.
- PostgreSQL, Nginx and HTTPS operational.
- Backend environment variables configured.
- Administrator SSH and sudo access available.
- Deployment script reviewed and approved.

### Application package structure

Each application release requires two compressed archives and their corresponding SHA-256 checksum files.

```text
backend-<commit-sha>.tar.gz
backend-package.sha256
frontend-<commit-sha>.tar.gz
frontend-package.sha256
```

The backend archive contains:

```text
LoginBus.jar
backend.sha256
backend-build-info.txt
source-commit.txt
```

The frontend archive contains:

```text
frontend/
├── index.html
└── ... static application files
frontend.sha256
frontend-build-info.txt
source-commit.txt
```

The backend checksum manifest contains the checksum of the executable JAR.

The frontend checksum manifest contains the checksum of every frontend static file.

Both source revision files must contain the same full Git commit SHA used in the package filenames.

The frontend must be built using the production configuration, with `/api/v1` as its API base path.

### Transferring application packages

From the workstation containing the validated application packages:

```bash
COMMIT_SHA="<approved-commit-sha>"

ssh -i ~/.ssh/xul-safe-test ubuntu@13.51.230.14 \
    "mkdir -p ~/incoming/$COMMIT_SHA"

scp -i ~/.ssh/xul-safe-test \
    "backend-$COMMIT_SHA.tar.gz" \
    backend-package.sha256 \
    "frontend-$COMMIT_SHA.tar.gz" \
    frontend-package.sha256 \
    "ubuntu@13.51.230.14:~/incoming/$COMMIT_SHA/"
```

The SSH username and key path shown above correspond to the initial administrator. Other administrators should use their individual SSH accounts and private keys.

On the application server:

```bash
COMMIT_SHA="<approved-commit-sha>"

cd "$HOME/incoming/$COMMIT_SHA"

sha256sum -c backend-package.sha256
sha256sum -c frontend-package.sha256
```

Both checksum validations must pass before deployment.

### Installing the deployment script

Transfer the approved deployment script from the infrastructure repository to the application server.

From the repository root on the administrator workstation:

```bash
scp -i ~/.ssh/xul-safe-test \
    infrastructure/scripts/deploy.sh \
    ubuntu@13.51.230.14:~/incoming/deploy.sh
```

On the application server:

```bash
bash -n "$HOME/incoming/deploy.sh"

sudo install -o root -g root -m 0755 \
    "$HOME/incoming/deploy.sh" \
    /opt/xul-safe/scripts/deploy.sh

sudo bash -n /opt/xul-safe/scripts/deploy.sh
```

The installed script should correspond to the approved infrastructure repository version.

### Executing deployment

On the application server:

```bash
COMMIT_SHA="<approved-commit-sha>"

cd "$HOME/incoming/$COMMIT_SHA"

sudo /opt/xul-safe/scripts/deploy.sh \
    "$COMMIT_SHA" \
    "backend-$COMMIT_SHA.tar.gz" \
    backend-package.sha256 \
    "frontend-$COMMIT_SHA.tar.gz" \
    frontend-package.sha256
```

The deployment script requires five arguments:

1. Full Git commit SHA.
2. Backend package path.
3. Backend package checksum file.
4. Frontend package path.
5. Frontend package checksum file.

A successful deployment returns exit code 0.

An unsuccessful deployment returns a non-zero exit code, including when automatic recovery successfully restores the previous release.

### Deployment validation and activation

The deployment script performs the following operations:

1. Validates privileges and required arguments.
2. Acquires an exclusive deployment lock.
3. Validates server prerequisites.
4. Creates a temporary staging directory.
5. Validates the backend package checksum and archive contents.
6. Extracts and validates the backend source revision and JAR.
7. Validates the frontend package checksum and archive contents.
8. Extracts and validates the frontend source revision.
9. Validates the frontend checksum manifest and individual static files.
10. Combines the validated backend and frontend artifacts.
11. Creates a permanent versioned release.
12. Validates application and Nginx file permissions.
13. Identifies the previous active release.
14. Stops the existing backend service.
15. Atomically switches the current release symbolic link.
16. Starts the backend service.
17. Waits for successful application readiness checks.
18. Enables the backend service at system startup.
19. Performs final backend and frontend validation.

Application package validation is completed before the existing backend service is stopped.

Temporary staging directories are automatically removed when the script exits.

Existing permanent release directories are not overwritten.

### Application health checks

Backend readiness is validated using the following local endpoint:

```text
http://127.0.0.1:8080/api/v1/auth/check-email
```

The health check uses the synthetic email address:

```text
deployment-check@example.invalid
```

A successful backend health check requires:

- Active backend systemd service.
- HTTP response status 200.
- Response indicating that the synthetic email address is available.

The deployment script uses the following readiness parameters:

| Parameter | Value |
|---|---|
| Startup timeout | 120 seconds |
| Health check interval | 5 seconds |
| HTTP request timeout | 3 seconds |
| Required consecutive successful checks | 3 |

Frontend availability is validated through the local Nginx HTTPS endpoint.

The frontend health check requires:

- Active Nginx service.
- Successful TLS certificate validation.
- HTTP response status 200.
- Response body matching the deployed frontend index file.

Local HTTPS validation uses the configured domain name with a loopback address override, avoiding dependency on external DNS resolution.

### Post-deployment verification

Confirm the active release:

```bash
readlink -f /opt/xul-safe/current
```

Confirm application services:

```bash
systemctl is-active xul-safe-backend nginx postgresql

systemctl is-enabled xul-safe-backend
```

Validate the public frontend:

```bash
curl -I https://test.uniqrwanda.com/
```

Validate the public backend API:

```bash
curl -fsS \
    'https://test.uniqrwanda.com/api/v1/auth/check-email?email=deployment-check@example.invalid'
```

Inspect the deployed artifacts:

```bash
sudo ls -lah /opt/xul-safe/current/
sudo ls -lah /opt/xul-safe/current/frontend/
```

Review application logs:

```bash
sudo journalctl -u xul-safe-backend -n 100 --no-pager
```

Review deployment logs:

```bash
sudo tail -n 100 /var/log/xul-safe-deploy.log
```

Review resource utilization:

```bash
free -h
df -h /
systemctl show xul-safe-backend -p MemoryCurrent
```

Application functionality must also be validated through the administrator interface and mobile applications.

### Automatic deployment recovery

If deployment fails after release activation begins, the deployment script attempts to restore the previous application release.

The recovery mechanism:

1. Collects backend service diagnostics.
2. Stops the unsuccessful backend deployment.
3. Restores the previous release symbolic link.
4. Starts the previous backend release.
5. Validates backend readiness.
6. Retains the unsuccessful release for investigation.

If no previous release exists, the script stops and disables the backend service and removes the current release symbolic link.

Automatic recovery does not delete persistent application data or restore the PostgreSQL database.

The initial backend-only release can be restored if the first combined deployment fails. However, restoring that release will not restore frontend availability.

If automatic recovery fails, manual administrator intervention is required.

### Deployment validation results

Initial backend deployment was successfully completed on 30 November 2026.

The initial backend release was built from:

```text
f27fcc25ec0ff7a415586541f707ffadfa474d3c
```

The backend successfully initialized its PostgreSQL schema, started through systemd and passed local and public HTTPS health checks.

The subsequent combined application packages were built from:

```text
0c3c13d65774153b035ff4be7b749878fecc5e3a
```

Backend build validation:

- Maven build completed successfully.
- 25 automated tests passed.
- No test failures, errors or skipped tests.
- Executable JAR integrity validated.

Frontend build validation:

- Angular production build completed successfully.
- Production API base path validated.
- No localhost API references detected in compiled JavaScript.
- All 50 frontend static file checksums validated.

Combined deployment script negative testing:

| Test | Result |
|---|---|
| Incorrect argument count | Passed |
| Missing frontend package | Passed |
| Missing frontend checksum file | Passed |
| Incorrect frontend package checksum | Passed |

All four negative tests returned exit code 1.

The existing backend remained operational throughout negative testing.

The active release and backend process ID remained unchanged. Temporary staging directories were removed successfully, and the original application package checksums remained valid.

Successful combined release activation and automatic recovery after activation remain pending runtime validation.

### Limitations

- Deployment requires a temporary backend service interruption.
- Application builds and package transfers are currently performed manually.
- The frontend archive validator currently supports a flat static-file directory structure.
- Existing release directories cannot be overwritten by the deployment script.
- Failed permanent releases are retained for investigation.
- Automatic recovery validates backend readiness but does not independently validate the restored frontend.
- Database schema changes are not automatically rolled back.
- Standalone manual rollback automation has not yet been implemented.
- Backend readiness checks do not validate every application endpoint.
- Frontend HTTP validation does not replace functional browser testing.
- Combined release activation and automatic recovery after activation have not yet been tested.


