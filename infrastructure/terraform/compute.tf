resource "aws_instance" "server" {
  ami                    = "ami-08e03b36885006906"
  instance_type          = "t3.small"
  subnet_id              = aws_subnet.public.id
  vpc_security_group_ids = [aws_security_group.server.id]
  key_name               = aws_key_pair.server.key_name

  credit_specification {
    cpu_credits = "standard"
  }

  metadata_options {
    http_endpoint = "enabled"
    http_tokens   = "required"
  }

  root_block_device {
    volume_type           = "gp3"
    volume_size           = 20
    encrypted             = true
    delete_on_termination = true
  }

  tags = {
    Name        = "xul-safe-test-server"
    Project     = "xul-safe"
    Environment = "test"
    ManagedBy   = "Terraform"
  }
}
