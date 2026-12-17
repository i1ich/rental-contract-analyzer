<#
.SYNOPSIS
  Checks which StepFun endpoint the stored key works on: pay-as-you-go (/v1) or Step Plan
  (/step_plan/v1). Sends a two-word prompt to each; prints HTTP results only, never the key.
.EXAMPLE
  ./scripts/check-stepfun.ps1
#>
param(
    [string]$Name = "/leaselens/stepfun-api-key",
    [string]$Model = "step-3.7-flash",
    [string]$Region = "sa-east-1"
)

$ErrorActionPreference = "Stop"

$key = aws ssm get-parameter --region $Region --name $Name --with-decryption --query Parameter.Value --output text
if ($LASTEXITCODE -ne 0) { throw "Could not read $Name" }

$body = @{ model = $Model; max_tokens = 200; messages = @(@{ role = "user"; content = "Reply: ok" }) } |
    ConvertTo-Json -Depth 4 -Compress

foreach ($base in "https://api.stepfun.ai/v1", "https://api.stepfun.ai/step_plan/v1") {
    try {
        $r = Invoke-RestMethod -Method Post -Uri "$base/chat/completions" -TimeoutSec 60 `
            -Headers @{ Authorization = "Bearer $key" } -ContentType "application/json" -Body $body
        Write-Host "$base  OK (model $($r.model), total tokens $($r.usage.total_tokens))"
    } catch {
        $detail = if ($_.ErrorDetails.Message) { $_.ErrorDetails.Message } else { $_.Exception.Message }
        Write-Host "$base  FAILED: $detail"
    }
}
