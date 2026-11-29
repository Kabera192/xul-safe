terraform {
  backend "s3" {
    bucket              = "xul-safe-terraform-state-427317381341"
    key                 = "bootstrap/terraform.tfstate"
    region              = "eu-north-1"
    encrypt             = true
    use_lockfile        = true
    allowed_account_ids = ["427317381341"]
  }
}
