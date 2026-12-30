resource "aws_ecs_task_definition" "service" {
  for_each                 = local.modules
  family                   = "${var.name}-${each.key}"
  network_mode             = "awsvpc"
  requires_compatibilities = ["FARGATE"]
  cpu                      = "256"
  memory                   = "512"
  execution_role_arn       = aws_iam_role.execution.arn
  container_definitions = jsonencode([{
    name         = each.key
    image        = "${aws_ecr_repository.service[each.key].repository_url}:${var.image_tag}"
    essential    = true
    stopTimeout  = 45
    portMappings = each.key == "api-service" ? [{ containerPort = 8080, protocol = "tcp" }] : []
    environment = [
      { name = "DB_URL", value = "jdbc:postgresql://${aws_db_instance.queue.address}:5432/jobqueue?sslmode=require" },
      { name = "DB_USER", value = "jobqueue" },
      { name = "REDIS_HOST", value = aws_elasticache_replication_group.queue.primary_endpoint_address },
      { name = "SPRING_DATA_REDIS_SSL_ENABLED", value = "true" },
      { name = "JAVA_TOOL_OPTIONS", value = "-XX:MaxRAMPercentage=65" }
    ]
    secrets = [
      { name = "DB_PASSWORD", valueFrom = "${aws_secretsmanager_secret.queue.arn}:DB_PASSWORD::" },
      { name = "REDIS_PASSWORD", valueFrom = "${aws_secretsmanager_secret.queue.arn}:REDIS_PASSWORD::" },
      { name = "API_KEY", valueFrom = "${aws_secretsmanager_secret.queue.arn}:API_KEY::" }
    ]
    logConfiguration = {
      logDriver = "awslogs"
      options = {
        awslogs-group         = aws_cloudwatch_log_group.service[each.key].name
        awslogs-region        = var.region
        awslogs-stream-prefix = "ecs"
      }
    }
  }])
  tags = local.tags
}

resource "aws_ecs_service" "service" {
  for_each         = var.deploy_services ? local.modules : toset([])
  name             = "${var.name}-${each.key}"
  cluster          = aws_ecs_cluster.queue.id
  task_definition  = aws_ecs_task_definition.service[each.key].arn
  desired_count    = each.key == "api-service" ? 1 : var.worker_count
  launch_type      = "FARGATE"
  platform_version = "1.4.0"
  network_configuration {
    subnets          = aws_subnet.public[*].id
    security_groups  = [aws_security_group.tasks.id]
    assign_public_ip = true
  }
  dynamic "load_balancer" {
    for_each = each.key == "api-service" ? [1] : []
    content {
      target_group_arn = aws_lb_target_group.api.arn
      container_name   = each.key
      container_port   = 8080
    }
  }
  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }
  depends_on = [aws_lb_listener.https, aws_iam_role_policy_attachment.execution,
  aws_iam_role_policy.secrets, aws_secretsmanager_secret_version.queue]
  tags = local.tags
}

resource "aws_budgets_budget" "monthly" {
  name         = "${var.name}-monthly"
  budget_type  = "COST"
  limit_amount = tostring(var.monthly_budget_usd)
  limit_unit   = "USD"
  time_unit    = "MONTHLY"
  notification {
    comparison_operator        = "GREATER_THAN"
    threshold                  = 80
    threshold_type             = "PERCENTAGE"
    notification_type          = "ACTUAL"
    subscriber_email_addresses = [var.budget_email]
  }
  notification {
    comparison_operator        = "GREATER_THAN"
    threshold                  = 100
    threshold_type             = "PERCENTAGE"
    notification_type          = "FORECASTED"
    subscriber_email_addresses = [var.budget_email]
  }
}

output "api_alb_dns" { value = aws_lb.api.dns_name }
output "ecr_repositories" { value = { for k, v in aws_ecr_repository.service : k => v.repository_url } }
output "region" { value = var.region }
