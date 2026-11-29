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
│   ├── xul-safe-backend.service
│   └── ssh/
	├── initial-admin.pub
    	└── admins/
        	└── clapton.pub
├── scripts/
	├── provision.sh
	└── provision-admins.sh
├── .gitignore
└── README.md
```

### terraform-bootstrap

Manages the S3 bucket responsible for storing Terraform state.

### terraform

Manages the application infrastructure, including the EC2 instance, networking, security groups, SSH key pair and Elastic IP.

### config

Contains server configuration files and the initial administrator's SSH public key.

### scripts

Contains Bash scripts responsible for provisioning and configuring the application server.

## 4. Infrastructure architecture

```text
                    Internet
                       |
                  Elastic IP
                       |
                Security Group
                       |
              EC2 - Ubuntu 24.04
                       |
                     Nginx
                    /     \
           Angular UI    Spring Boot
                         127.0.0.1:8080
                               |
                          PostgreSQL
                         127.0.0.1:5432
```

The backend and database ports are not exposed directly to the internet.

Nginx serves the Angular frontend and acts as a reverse proxy for backend API requests and uploaded files.

HTTPS configuration is pending.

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
├── current/                 # Release symlink, pending deployment
├── config/
│   └── backend.env
├── data/
│   ├── .env
│   ├── uploads/
│   └── incident-storage/
└── scripts/
```

Application releases are intended to be stored in separate versioned directories.

The `current` symbolic link will identify the active release once the application has been deployed.

Persistent application data is stored separately from application releases.

The backend runs under the dedicated `xulsafe` system account.

## 11. Server provisioning

The `scripts/provision.sh` script is responsible for:

- Updating Ubuntu packages.
- Configuring persistent swap.
- Creating the application service account.
- Creating application directories and permissions.
- Installing Java 21.
- Installing PostgreSQL 16.
- Creating the application database and database role.
- Installing and configuring Nginx.
- Installing the backend systemd service.
- Configuring backend environment variables.

The script must be executed with root privileges.

The current script expects the backend environment file to exist before database configuration and expects the Nginx and systemd configuration files under `/home/ubuntu/`.

Provisioning should not be rerun on an active environment without reviewing the script and its potential impact.

Full provisioning repeatability validation is pending.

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

Currently configured variables:

| Variable | Purpose |
|---|---|
| DB_URL | PostgreSQL JDBC connection URL |
| DB_USER | Database application role |
| DB_PWD | Database password |
| JWT_SECRET | JWT signing secret |
| JWT_ISSUER | JWT token issuer |

Additional configuration will be required for SMTP and initial administrator setup.

The JWT signing secret is generated during provisioning and preserved across subsequent provisioning runs.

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

The backend service is currently installed but has not been enabled or started. Application deployment must be completed first.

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

## 17. Change management

- Infrastructure changes must be submitted through pull requests.
- Changes must be reviewed and approved before being applied.
- Application deployments must use approved versions from the main branch.
- Terraform plans must be reviewed before execution.
- Manual infrastructure changes should be avoided.
- Secrets, private keys, Terraform state and saved execution plans must not be committed.

## 18. Current implementation status


