terraform {
  required_providers {
    aws = {
      source = "hashicorp/aws"
    }
  }
}

provider "aws" {
  region              = "eu-north-1"
  allowed_account_ids = ["427317381341"]
}
