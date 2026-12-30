data "aws_availability_zones" "available" { state = "available" }
data "aws_caller_identity" "current" {}

locals {
  modules = toset(["api-service", "worker-service"])
  tags    = { Project = var.name, Environment = "demo" }
}

resource "aws_vpc" "queue" {
  cidr_block           = "10.42.0.0/16"
  enable_dns_hostnames = true
  enable_dns_support   = true
  tags                 = local.tags
}
resource "aws_internet_gateway" "queue" {
  vpc_id = aws_vpc.queue.id
  tags   = local.tags
}
resource "aws_subnet" "public" {
  count                   = 2
  vpc_id                  = aws_vpc.queue.id
  cidr_block              = cidrsubnet(aws_vpc.queue.cidr_block, 8, count.index)
  availability_zone       = data.aws_availability_zones.available.names[count.index]
  map_public_ip_on_launch = true
  tags                    = local.tags
}
resource "aws_subnet" "private" {
  count             = 2
  vpc_id            = aws_vpc.queue.id
  cidr_block        = cidrsubnet(aws_vpc.queue.cidr_block, 8, count.index + 10)
  availability_zone = data.aws_availability_zones.available.names[count.index]
  tags              = local.tags
}
resource "aws_route_table" "public" {
  vpc_id = aws_vpc.queue.id
  route {
    cidr_block = "0.0.0.0/0"
    gateway_id = aws_internet_gateway.queue.id
  }
  tags = local.tags
}
resource "aws_route_table_association" "public" {
  count          = 2
  subnet_id      = aws_subnet.public[count.index].id
  route_table_id = aws_route_table.public.id
}
resource "aws_security_group" "alb" {
  name_prefix = "${var.name}-alb-"
  vpc_id      = aws_vpc.queue.id
  ingress {
    from_port   = 443
    to_port     = 443
    protocol    = "tcp"
    cidr_blocks = ["0.0.0.0/0"]
  }
  egress {
    from_port   = 0
    to_port     = 0
    protocol    = "-1"
    cidr_blocks = ["0.0.0.0/0"]
  }
  tags = local.tags
}
resource "aws_security_group" "tasks" {
  name_prefix = "${var.name}-tasks-"
  vpc_id      = aws_vpc.queue.id
  ingress {
    from_port       = 8080
    to_port         = 8080
    protocol        = "tcp"
    security_groups = [aws_security_group.alb.id]
  }
  egress {
    from_port   = 0
    to_port     = 0
    protocol    = "-1"
    cidr_blocks = ["0.0.0.0/0"]
  }
  tags = local.tags
}
resource "aws_security_group" "data" {
  name_prefix = "${var.name}-data-"
  vpc_id      = aws_vpc.queue.id
  ingress {
    from_port       = 5432
    to_port         = 5432
    protocol        = "tcp"
    security_groups = [aws_security_group.tasks.id]
  }
  ingress {
    from_port       = 6379
    to_port         = 6379
    protocol        = "tcp"
    security_groups = [aws_security_group.tasks.id]
  }
  tags = local.tags
}

resource "random_password" "database" {
  length  = 32
  special = false
}
resource "random_password" "redis" {
  length  = 32
  special = false
}
resource "random_password" "api" {
  length  = 40
  special = false
}
resource "aws_db_subnet_group" "queue" {
  name       = var.name
  subnet_ids = aws_subnet.private[*].id
  tags       = local.tags
}
resource "aws_db_instance" "queue" {
  identifier                 = var.name
  engine                     = "postgres"
  instance_class             = "db.t4g.micro"
  allocated_storage          = 20
  storage_type               = "gp3"
  storage_encrypted          = true
  db_name                    = "jobqueue"
  username                   = "jobqueue"
  password                   = random_password.database.result
  db_subnet_group_name       = aws_db_subnet_group.queue.name
  vpc_security_group_ids     = [aws_security_group.data.id]
  publicly_accessible        = false
  multi_az                   = false
  backup_retention_period    = 1
  deletion_protection        = var.deletion_protection
  skip_final_snapshot        = false
  final_snapshot_identifier  = "${var.name}-final"
  auto_minor_version_upgrade = true
  tags                       = local.tags
}
resource "aws_elasticache_subnet_group" "queue" {
  name       = var.name
  subnet_ids = aws_subnet.private[*].id
}
resource "aws_elasticache_replication_group" "queue" {
  replication_group_id       = var.name
  description                = "Job ID delivery queue"
  engine                     = "redis"
  engine_version             = "7.1"
  node_type                  = "cache.t4g.micro"
  num_cache_clusters         = 1
  subnet_group_name          = aws_elasticache_subnet_group.queue.name
  security_group_ids         = [aws_security_group.data.id]
  at_rest_encryption_enabled = true
  transit_encryption_enabled = true
  auth_token                 = random_password.redis.result
  tags                       = local.tags
}

resource "aws_secretsmanager_secret" "queue" {
  name                    = "${var.name}/application"
  recovery_window_in_days = 7
  tags                    = local.tags
}
resource "aws_secretsmanager_secret_version" "queue" {
  secret_id = aws_secretsmanager_secret.queue.id
  secret_string = jsonencode({
    DB_PASSWORD    = random_password.database.result
    REDIS_PASSWORD = random_password.redis.result
    API_KEY        = random_password.api.result
  })
}
resource "aws_ecr_repository" "service" {
  for_each             = local.modules
  name                 = "${var.name}/${each.key}"
  image_tag_mutability = "IMMUTABLE"
  image_scanning_configuration { scan_on_push = true }
  tags = local.tags
}
resource "aws_ecr_lifecycle_policy" "service" {
  for_each   = local.modules
  repository = aws_ecr_repository.service[each.key].name
  policy = jsonencode({ rules = [{ rulePriority = 1, description = "Keep latest 10 images", selection = {
    tagStatus = "any", countType = "imageCountMoreThan", countNumber = 10
  }, action = { type = "expire" } }] })
}
resource "aws_cloudwatch_log_group" "service" {
  for_each          = local.modules
  name              = "/ecs/${var.name}/${each.key}"
  retention_in_days = 7
  tags              = local.tags
}
resource "aws_iam_role" "execution" {
  name_prefix = "${var.name}-execution-"
  assume_role_policy = jsonencode({ Version = "2012-10-17", Statement = [{ Effect = "Allow",
  Principal = { Service = "ecs-tasks.amazonaws.com" }, Action = "sts:AssumeRole" }] })
}
resource "aws_iam_role_policy_attachment" "execution" {
  role       = aws_iam_role.execution.name
  policy_arn = "arn:aws:iam::aws:policy/service-role/AmazonECSTaskExecutionRolePolicy"
}
resource "aws_iam_role_policy" "secrets" {
  role = aws_iam_role.execution.id
  policy = jsonencode({ Version = "2012-10-17", Statement = [{ Effect = "Allow", Action = ["secretsmanager:GetSecretValue"],
  Resource = aws_secretsmanager_secret.queue.arn }] })
}
resource "aws_ecs_cluster" "queue" {
  name = var.name
  tags = local.tags
}
resource "aws_lb" "api" {
  name               = "${var.name}-api"
  internal           = false
  load_balancer_type = "application"
  security_groups    = [aws_security_group.alb.id]
  subnets            = aws_subnet.public[*].id
  tags               = local.tags
}
resource "aws_lb_target_group" "api" {
  name        = "${var.name}-api"
  port        = 8080
  protocol    = "HTTP"
  target_type = "ip"
  vpc_id      = aws_vpc.queue.id
  health_check { path = "/actuator/health" }
  tags = local.tags
}
resource "aws_lb_listener" "https" {
  load_balancer_arn = aws_lb.api.arn
  port              = 443
  protocol          = "HTTPS"
  certificate_arn   = var.certificate_arn
  ssl_policy        = "ELBSecurityPolicy-TLS13-1-2-2021-06"
  default_action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.api.arn
  }
}
