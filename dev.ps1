$ErrorActionPreference = 'Stop'
$envFile = Join-Path $PSScriptRoot '.env.local'
if (-not (Test-Path -LiteralPath $envFile -PathType Leaf)) {
    throw 'Create .env.local using the local setup instructions in SECURITY-HARDENING.md.'
}

$settings = ConvertFrom-StringData (Get-Content -LiteralPath $envFile -Raw)
if ($settings['SPRING_PROFILES_ACTIVE'] -cne 'local' -or
    [string]::IsNullOrWhiteSpace($settings['LAWMIS_JWT_SECRET'])) {
    throw '.env.local must select the local profile and supply a local JWT key.'
}

$names = 'SPRING_PROFILES_ACTIVE', 'LAWMIS_JWT_SECRET', 'SPRING_DATASOURCE_PASSWORD',
    'LAWMIS_SESSION_BROWSERORIGIN', 'LAWMIS_SESSION_SECURECOOKIES',
    'LAWMIS_LOCAL_SEED_ENABLED', 'LAWMIS_LOCAL_SEED_USERNAME',
    'LAWMIS_LOCAL_SEED_EMAIL', 'LAWMIS_LOCAL_SEED_PASSWORD'
# A process-level setting takes precedence over the optional per-user Windows fallback.
if (-not $env:SPRING_MAIL_PASSWORD) {
    $mailFile = Join-Path $PSScriptRoot '.mail-password.local.dpapi'
    if (-not $settings['SPRING_MAIL_PASSWORD'] -and (Test-Path -LiteralPath $mailFile)) {
        $protected = ConvertTo-SecureString ([IO.File]::ReadAllText($mailFile))
        $settings['SPRING_MAIL_PASSWORD'] = [PSCredential]::new('mail', $protected).GetNetworkCredential().Password
    }
    $names += 'SPRING_MAIL_PASSWORD'
}
$previous = @{}
Push-Location -LiteralPath $PSScriptRoot
try {
    foreach ($name in $names) {
        $previous[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
        [Environment]::SetEnvironmentVariable($name, $settings[$name], 'Process')
    }
    & .\mvnw.cmd spring-boot:run
}
finally {
    foreach ($name in $previous.Keys) {
        [Environment]::SetEnvironmentVariable($name, $previous[$name], 'Process')
    }
    Pop-Location
}
