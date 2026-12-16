# Starts the backend for local development against the database named in .env.dev.local.
# Spring does not read .env files by itself, so this loads them into this process first:
# .env.dev.local (database) and, if present, .env (Toss test keys). Both are git-ignored.
# The mock bank and the demo scenario panel are switched on. Usage, from any folder:  backend\run-dev.ps1
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot
foreach ($file in '.env.dev.local', '.env') {
    if (Test-Path $file) {
        Get-Content $file | ForEach-Object {
            if ($_ -match '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$') {
                Set-Item "env:$($matches[1])" $matches[2].Trim().Trim('"').Trim("'")
            }
        }
    }
}
if (-not $env:DB_URL) { throw 'backend\.env.dev.local was not found or has no DB_URL' }
if (-not $env:MOCK_BANK_ENABLED) { $env:MOCK_BANK_ENABLED = 'true' }
if (-not $env:DEMO_SCENARIOS_ENABLED) { $env:DEMO_SCENARIOS_ENABLED = 'true' }
if (-not $env:JAVA_HOME) {
    $jdk = Get-ChildItem 'C:\Program Files\Eclipse Adoptium' -Directory -Filter 'jdk-21*' -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($jdk) { $env:JAVA_HOME = $jdk.FullName }
}
.\mvnw.cmd spring-boot:run
