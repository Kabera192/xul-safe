resource "aws_eip" "server" {
  domain = "vpc"

  tags = {
    Name        = "xul-safe-test-eip"
    Project     = "xul-safe"
    Environment = "test"
    ManagedBy   = "Terraform"
  }
}

resource "aws_eip_association" "server" {
  instance_id   = aws_instance.server.id
  allocation_id = aws_eip.server.id

  depends_on = [
    aws_internet_gateway.main,
    aws_route_table_association.public
  ]
}
