resource "aws_key_pair" "server" {
  key_name   = "xul-safe-test-key"
  public_key = file("${path.module}/../config/ssh/initial-admin.pub")

  tags = {
    Name        = "xul-safe-test-key"
    Project     = "xul-safe"
    Environment = "test"
    ManagedBy   = "Terraform"
  }
}
