# Builds the one jar that is deployed, without Docker: the Vue build goes into the jar as static
# resources, the same way the Dockerfile does it. Tests are not run here.
# Usage, from any folder:  backend\package.ps1   then   java -jar backend\target\ledgerly-0.1.0.jar
$ErrorActionPreference = 'Stop'
$static = Join-Path $PSScriptRoot 'src\main\resources\static'
Push-Location (Join-Path $PSScriptRoot '..\frontend')
try {
    npm ci
    if ($LASTEXITCODE) { throw 'npm ci failed' }
    npm run build
    if ($LASTEXITCODE) { throw 'frontend build failed' }
    if (Test-Path -LiteralPath $static) { Remove-Item -LiteralPath $static -Recurse -Force -Confirm:$false }
    Copy-Item -Path 'dist' -Destination $static -Recurse
} finally { Pop-Location }
if (-not $env:JAVA_HOME) {
    $jdk = Get-ChildItem 'C:\Program Files\Eclipse Adoptium' -Directory -Filter 'jdk-21*' -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($jdk) { $env:JAVA_HOME = $jdk.FullName }
}
Set-Location $PSScriptRoot
.\mvnw.cmd -q -DskipTests package
if ($LASTEXITCODE) { throw 'package failed' }
"Built $(Join-Path $PSScriptRoot 'target\ledgerly-0.1.0.jar')"