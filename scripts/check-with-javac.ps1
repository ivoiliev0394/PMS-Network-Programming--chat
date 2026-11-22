$ErrorActionPreference = "Stop"
Set-Location (Join-Path $PSScriptRoot "..")
New-Item -ItemType Directory -Force -Path "out" | Out-Null
$modules = @("chat-common", "chat-server", "chat-client-console", "chat-tests")
$files = @($modules | ForEach-Object { Get-ChildItem -Path (Join-Path $_ "src/main/java") -Recurse -Filter "*.java" -File } | ForEach-Object { $_.FullName })
& javac --release 21 -encoding UTF-8 -d out @files
if ($LASTEXITCODE -ne 0) { throw "javac compilation failed" }
& java -cp out labnet.demo.Demo all
if ($LASTEXITCODE -ne 0) { throw "Demo all failed" }
