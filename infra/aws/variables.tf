variable "region" {
  type    = string
  default = "us-east-1"
}
variable "name" {
  type    = string
  default = "jobqueue"
  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{2,19}$", var.name))
    error_message = "Use 3–20 lowercase letters, digits or hyphens, starting with a letter."
  }
}
variable "certificate_arn" {
  type        = string
  description = "ACM certificate ARN in the deployment region for the API domain."
}
variable "budget_email" {
  type        = string
  description = "Email address for AWS budget alerts."
}
variable "monthly_budget_usd" {
  type    = number
  default = 50
  validation {
    condition     = var.monthly_budget_usd > 0
    error_message = "Budget must be positive."
  }
}
variable "deploy_services" {
  type        = bool
  default     = false
  description = "Enable after pushing both images to ECR."
}
variable "image_tag" {
  type    = string
  default = "v1"
}
variable "worker_count" {
  type    = number
  default = 1
  validation {
    condition     = var.worker_count >= 1 && var.worker_count <= 3 && floor(var.worker_count) == var.worker_count
    error_message = "Worker count must be an integer from 1 to 3."
  }
}
variable "deletion_protection" {
  type    = bool
  default = true
}
