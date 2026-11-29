$ErrorActionPreference = "Stop"
Set-Location (Join-Path $PSScriptRoot "..")
$command = Get-Command mvn.cmd -ErrorAction SilentlyContinue
if (-not $command) { $command = Get-Command mvn -ErrorAction SilentlyContinue }
if ($command) { $maven = $command.Source }
elseif ($env:MAVEN_HOME -and (Test-Path (Join-Path $env:MAVEN_HOME 'bin/mvn.cmd'))) { $maven = Join-Path $env:MAVEN_HOME 'bin/mvn.cmd' }
else { throw 'Maven 3.9+ is required. Set MAVEN_HOME or use the IntelliJ Maven panel.' }
& $maven -version
if ($LASTEXITCODE -ne 0) { throw 'Maven unavailable' }
& $maven clean install @args
if ($LASTEXITCODE -ne 0) { throw "Maven build failed ($LASTEXITCODE)" }
