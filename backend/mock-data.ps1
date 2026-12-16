# Loads generated MOCK data into demo tenants of the database named in .env.dev.local.
# This is the only way the generator runs: a normal start (run-dev.ps1) never loads data.
# It refuses tenants that are not demo tenants and tenants that already hold generated data.
# The application starts on a random port, loads the data and ends by itself.
# Usage:  backend\mock-data.ps1 -Tenants moa-trade,nuri-supply -Orders 20000
param(
    [Parameter(Mandatory = $true)][string[]]$Tenants,
    [int]$Orders = 20000,
    [int]$Customers = 200,
    [int]$Items = 500,
    [int]$Months = 18,
    [long]$Seed = 20260101,
    [string]$AsOf = ''
)
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot
if (Test-Path '.env.dev.local') {
    Get-Content '.env.dev.local' | ForEach-Object {
        if ($_ -match '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$') {
            Set-Item "env:$($matches[1])" $matches[2].Trim().Trim('"').Trim("'")
        }
    }
}
if (-not $env:DB_URL) { throw 'backend\.env.dev.local was not found or has no DB_URL' }
if (-not $env:JAVA_HOME) {
    $jdk = Get-ChildItem 'C:\Program Files\Eclipse Adoptium' -Directory -Filter 'jdk-21*' -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($jdk) { $env:JAVA_HOME = $jdk.FullName }
}
$arguments = "--server.port=0 --ledgerly.mockdata.tenants=$($Tenants -join ',') " +
    "--ledgerly.mockdata.orders=$Orders --ledgerly.mockdata.customers=$Customers --ledgerly.mockdata.items=$Items " +
    "--ledgerly.mockdata.months=$Months --ledgerly.mockdata.seed=$Seed --ledgerly.mockdata.as-of=$AsOf"
.\mvnw.cmd -q spring-boot:run "-Dspring-boot.run.arguments=$arguments" "-Dspring-boot.run.jvmArguments=-Xmx2g"