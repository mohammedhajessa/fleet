# Sign a previously built unsigned DPC APK with the local v153 signing identity.
[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string] $UnsignedApk,
    [Parameter(Mandatory)] [string] $OutputApk
)

$ErrorActionPreference = 'Stop'
$fingerprint = 'bb7ac04b37293ca071bc1c97568f4a467e96a8f6b3dca07b72fbf53d409d42a7'
$keystore = Join-Path (Split-Path -Parent $PSScriptRoot) 'secrets\android-signing\fleet-dpc-local.p12'
$passwordFile = Join-Path $env:LOCALAPPDATA 'FleetPlatform\android-signing\password.dpapi'
$tools = Join-Path $env:ANDROID_SDK_ROOT 'build-tools\36.0.0'
$apksigner = Join-Path $tools 'lib\apksigner.jar'
$zipalign = Join-Path $tools 'zipalign.exe'
$aapt = Join-Path $tools 'aapt.exe'
$java = (Get-Command java.exe -CommandType Application).Source
$inputApk = (Resolve-Path -LiteralPath $UnsignedApk).Path
$output = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutputApk)
if (Test-Path -LiteralPath $output) { throw 'The output APK already exists.' }

& $java -jar $apksigner verify $inputApk 2>$null | Out-Null
if ($LASTEXITCODE -eq 0) { throw 'Supply the unsigned build output instead of an already signed APK.' }
$metadata = @(& $aapt dump badging $inputApk)
$package = [regex]::Match(($metadata -join "`n"), "(?m)^package: name='com\.fleet\.dpc' versionCode='([0-9]+)'")
if ($LASTEXITCODE -ne 0 -or !$package.Success -or [long]$package.Groups[1].Value -lt 153) {
    throw 'Expected a com.fleet.dpc release with versionCode 153 or higher.'
}
$manifest = @(& $aapt dump xmltree $inputApk AndroidManifest.xml)
if ($LASTEXITCODE -ne 0 -or -not ($manifest -match 'android:name.*"com\.fleet\.dpc\.feature\.devicepolicy\.FleetDeviceAdminReceiver"')) {
    throw 'DPC device-admin receiver is missing.'
}
& $zipalign -c 4 $inputApk
if ($LASTEXITCODE -ne 0) { throw 'Unsigned APK alignment check failed.' }

$staging = Join-Path (Split-Path -Parent $output) ('.sign-' + [guid]::NewGuid().ToString('N') + '.apk')
$password = ConvertTo-SecureString ([IO.File]::ReadAllText($passwordFile))
$passwordHandle = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($password)
try {
    $start = [Diagnostics.ProcessStartInfo]::new($java)
    $start.UseShellExecute = $false
    $start.Environment['FLEET_DPC_SIGNING_PASSWORD'] =
        [Runtime.InteropServices.Marshal]::PtrToStringBSTR($passwordHandle)
    foreach ($argument in @('-jar', $apksigner, 'sign', '--ks', $keystore, '--ks-key-alias', 'fleet-dpc-local',
            '--ks-pass', 'env:FLEET_DPC_SIGNING_PASSWORD', '--out', $staging, $inputApk)) {
        $start.ArgumentList.Add($argument)
    }
    try { $process = [Diagnostics.Process]::Start($start) }
    finally { $start.Environment.Remove('FLEET_DPC_SIGNING_PASSWORD') | Out-Null }
    try {
        $process.WaitForExit()
        if ($process.ExitCode -ne 0) { throw 'Offline APK signing failed.' }
    } finally { $process.Dispose() }

    $signature = @(& $java -jar $apksigner verify --verbose --print-certs $staging)
    if ($LASTEXITCODE -ne 0 -or
        $signature -cnotcontains "Signer #1 certificate SHA-256 digest: $fingerprint" -or
        $signature -cnotcontains 'Number of signers: 1' -or
        -not ($signature -match '^Verified using v2 scheme .*: true$') -or
        -not ($signature -match '^Verified using v3 scheme .*: true$')) {
        throw 'Signed APK failed signature or certificate verification.'
    }
    & $zipalign -c 4 $staging
    if ($LASTEXITCODE -ne 0) { throw 'Signed APK alignment check failed.' }
    [IO.File]::Move($staging, $output)
    Write-Output "Certificate SHA-256: $fingerprint"
    Get-FileHash -LiteralPath $output -Algorithm SHA256
} finally {
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($passwordHandle)
    $password.Dispose()
    foreach ($temp in @($staging, "$staging.idsig")) {
        if (Test-Path -LiteralPath $temp) { Remove-Item -LiteralPath $temp }
    }
}
