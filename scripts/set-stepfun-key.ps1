<#
.SYNOPSIS
  Stores the StepFun API key in SSM (SecureString). Input is hidden; the key never appears on
  screen, in shell history or in the repo.
.EXAMPLE
  ./scripts/set-stepfun-key.ps1
#>
param(
    [string]$Name = "/leaselens/stepfun-api-key",
    [string]$Region = "sa-east-1"
)

$ErrorActionPreference = "Stop"

$secure = Read-Host -AsSecureString "Paste the StepFun API key (aws_key_rca1) and press Enter"
$key = (New-Object System.Net.NetworkCredential("", $secure)).Password.Trim()
if (-not $key) { throw "Empty key, nothing stored." }

# Through a file: keeps the key off the aws command line (visible in the process list).
$tmp = New-TemporaryFile
try {
    $json = @{ Name = $Name; Type = "SecureString"; Value = $key; Overwrite = $true } | ConvertTo-Json -Compress
    [System.IO.File]::WriteAllText($tmp.FullName, $json, (New-Object System.Text.UTF8Encoding($false)))
    aws ssm put-parameter --region $Region --cli-input-json "file://$($tmp.FullName)" --query Version --output text
    if ($LASTEXITCODE -ne 0) { throw "aws ssm put-parameter failed (exit $LASTEXITCODE)" }
} finally {
    Remove-Item $tmp.FullName -Force
}

Write-Host "Stored $Name (length $($key.Length))."
