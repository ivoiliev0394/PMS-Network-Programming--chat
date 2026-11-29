# Compatibility entry point: Step 4 requires dependencies managed by Maven.
& (Join-Path $PSScriptRoot 'check-with-maven.ps1') @args
