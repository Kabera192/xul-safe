output "instance_id" {
  description = "EC2 instance ID"
  value       = aws_instance.server.id
}

output "public_ip" {
  description = "Elastic IP of the test server"
  value       = aws_eip.server.public_ip
}

output "private_ip" {
  description = "Private IP of the test server"
  value       = aws_instance.server.private_ip
}

output "ssh_command" {
  description = "Command to connect to the test server"
  value       = "ssh -i ~/.ssh/xul-safe-test ubuntu@${aws_eip.server.public_ip}"
}
