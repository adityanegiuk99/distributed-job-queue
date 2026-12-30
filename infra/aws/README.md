# AWS deployment runbook

## Requirements

Install Terraform 1.6+, AWS CLI v2, Docker and PowerShell. Configure an AWS profile with permissions to create the resources in the Terraform files. Obtain an ACM certificate for your API domain in the chosen region. You need control of that domain to point a DNS record at the load balancer.

This deployment creates billable resources, including an ALB, Fargate tasks, RDS, ElastiCache, public IPv4 addresses, ECR, Secrets Manager and logs. Review the Terraform plan and current AWS pricing before applying. Budget notifications cover the account and can be delayed. They do not enforce a spending cap.

The tasks use public subnets for outbound access without a NAT gateway. Their inbound security group accepts API traffic only from the load balancer. RDS and Redis use private subnets. The database and cache are single-instance deployments to limit cost. This configuration does not provide Multi-AZ failover.

## Configure and provision

Copy `terraform.tfvars.example` to `terraform.tfvars` in this directory. Set the region, certificate ARN, alert email and a unique project name. Keep Terraform state secure. It contains generated passwords. The example uses local state. Configure an encrypted, access-controlled remote backend before team or production use.

From the repository root run

```powershell
terraform -chdir=infra/aws init
terraform -chdir=infra/aws validate
terraform -chdir=infra/aws plan -out=bootstrap.tfplan
terraform -chdir=infra/aws apply bootstrap.tfplan
```

The first apply creates infrastructure with `deploy_services=false`. RDS, Redis and the load balancer incur charges even before ECS services start.

## Publish and start

Use the same AWS profile and region as Terraform.

```powershell
$region = terraform -chdir=infra/aws output -raw region
$repos = terraform -chdir=infra/aws output -json ecr_repositories | ConvertFrom-Json
$account = aws sts get-caller-identity --query Account --output text
aws ecr get-login-password --region $region | docker login --username AWS --password-stdin "$account.dkr.ecr.$region.amazonaws.com"
$tag = 'v1'
foreach ($module in @('api-service', 'worker-service')) {
  $repo = $repos.$module
  docker build --platform linux/amd64 --build-arg "MODULE=$module" -t "${repo}:$tag" .
  if ($LASTEXITCODE -ne 0) { throw "Build failed for $module" }
  docker push "${repo}:$tag"
  if ($LASTEXITCODE -ne 0) { throw "Push failed for $module" }
}
terraform -chdir=infra/aws plan -var="deploy_services=true" -var="image_tag=$tag" -out=services.tfplan
terraform -chdir=infra/aws apply services.tfplan
terraform -chdir=infra/aws output -raw api_alb_dns
```

Point the certificate's domain to the ALB DNS name using a CNAME or Route 53 alias. Use HTTPS with that domain. Retrieve the API key from the Secrets Manager secret named `<name>/application` using an authorized identity. Do not print it in logs or commit it. ECS injects the database, Redis and API credentials from the same secret.

For a new release, publish a new immutable image tag and apply with that tag. Keep `deploy_services=true` in your environment-specific variables for subsequent applies. Review plans for replacement of resources. Check ECS service events and CloudWatch logs if tasks fail to start. Flyway runs on application startup.

## Cleanup

First stop the services by applying with `deploy_services=false`. To destroy the demo, explicitly set `deletion_protection=false`, apply that change, then review and apply a destroy plan. Deleting the database is irreversible. Terraform requests a final RDS snapshot, which can incur ongoing storage charges. Review snapshots, retained secrets and any other remaining charges in the AWS console.

```powershell
terraform -chdir=infra/aws apply -var="deploy_services=false"
terraform -chdir=infra/aws apply -var="deploy_services=false" -var="deletion_protection=false"
terraform -chdir=infra/aws plan -destroy -var="deletion_protection=false" -out=destroy.tfplan
terraform -chdir=infra/aws apply destroy.tfplan
```

The worker count is capped at three in Terraform. Budget alerts, short log retention and image lifecycle rules help control costs. An operational deployment also needs monitoring, alarms, backup restore exercises, key rotation and a remote state backend.
