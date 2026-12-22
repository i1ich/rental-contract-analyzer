<#
.SYNOPSIS
  Checks Get-NextExpiry in new-license-key.ps1 against spec/vectors/license_expiry.jsonl.

.DESCRIPTION
  Loads only that function from the script, so nothing is created and AWS is never called.
  Works in Windows PowerShell 5.1 and PowerShell 7. Exits 1 on any mismatch.
#>
$ErrorActionPreference = "Stop"

$errors = $null
$ast = [System.Management.Automation.Language.Parser]::ParseFile(
    (Join-Path $PSScriptRoot "new-license-key.ps1"), [ref]$null, [ref]$errors)
if ($errors) { throw "new-license-key.ps1 does not parse: $($errors[0].Message)" }
$function = $ast.Find({
        param($node)
        $node -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $node.Name -eq "Get-NextExpiry"
    }, $true)
if (-not $function) { throw "Get-NextExpiry not found in new-license-key.ps1" }
. ([scriptblock]::Create($function.Extent.Text))

$utc = [Globalization.DateTimeStyles]"AssumeUniversal, AdjustToUniversal"
$invariant = [Globalization.CultureInfo]::InvariantCulture
$count = 0
$failed = 0
foreach ($line in [System.IO.File]::ReadAllLines((Join-Path $PSScriptRoot "../spec/vectors/license_expiry.jsonl"))) {
    # By regex: ConvertFrom-Json turns ISO strings into dates in PowerShell 7 but not in 5.1.
    if ($line -notmatch '"createdAt":"([^"]+)".*"out":"([^"]+)"') { throw "Unexpected vector: $line" }
    $createdAt = $Matches[1]
    $expected = $Matches[2]
    $actual = Get-NextExpiry ([DateTime]::Parse($createdAt, $invariant, $utc))
    $count++
    if ($actual -ne $expected) {
        $failed++
        Write-Host "MISMATCH createdAt=${createdAt}: expected $expected, got $actual"
    }
}
if ($count -eq 0) { throw "No vectors found" }
Write-Host "license_expiry: $($count - $failed) of $count vectors pass"
if ($failed) { exit 1 }
