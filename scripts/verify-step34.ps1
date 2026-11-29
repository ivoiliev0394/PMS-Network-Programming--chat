# Run only against the disposable test database. This suite destroys its schema.
$ErrorActionPreference = 'Stop'
foreach ($key in @('PMS_TEST_DB_URL','PMS_TEST_DB_USER','PMS_TEST_DB_PASSWORD')) {
    if (-not [Environment]::GetEnvironmentVariable($key)) { throw "Missing $key" }
}
if ($env:PMS_TEST_DB_RESET -cne 'YES') { throw 'Set PMS_TEST_DB_RESET=YES after verifying that pms_chat_test is disposable.' }
& (Join-Path $PSScriptRoot 'check-with-maven.ps1')
