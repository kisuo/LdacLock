# Builds LdacLock.apk with the Android SDK command-line tools only (no Gradle, no downloads).
# Needs JAVA_HOME (JDK 17) and ANDROID_HOME (platform android-36 + any build-tools).
# Usage:  powershell -ExecutionPolicy Bypass -File build.ps1 [-OutDir <short work dir>]
param(
    [string]$OutDir = (Join-Path $PSScriptRoot 'out'),
    [string]$Keystore = (Join-Path $env:USERPROFILE '.android\debug.keystore')
)
$ErrorActionPreference = 'Stop'

$package = 'app.ldaclock'
$minSdk = 33
$targetSdk = 36
$versionCode = 4
$versionName = '1.0.3'

if (-not $env:JAVA_HOME) { throw 'JAVA_HOME is not set' }
if (-not $env:ANDROID_HOME) { throw 'ANDROID_HOME is not set' }
$javac = Join-Path $env:JAVA_HOME 'bin\javac.exe'
$jar = Join-Path $env:JAVA_HOME 'bin\jar.exe'
$keytool = Join-Path $env:JAVA_HOME 'bin\keytool.exe'
$platform = Join-Path $env:ANDROID_HOME "platforms\android-$targetSdk\android.jar"
$buildTools = Get-ChildItem (Join-Path $env:ANDROID_HOME 'build-tools') -Directory |
    Sort-Object Name -Descending | Select-Object -First 1 -ExpandProperty FullName
if (-not (Test-Path $platform)) { throw "Missing $platform" }
if (-not $buildTools) { throw 'No build-tools installed' }
$env:PATH = (Join-Path $env:JAVA_HOME 'bin') + ';' + $env:PATH

function Invoke-Tool {
    param([string]$Exe, [string[]]$ToolArgs)
    & $Exe @ToolArgs
    if ($LASTEXITCODE -ne 0) { throw "$([IO.Path]::GetFileName($Exe)) failed with exit code $LASTEXITCODE" }
}

$src = Join-Path $PSScriptRoot 'app\src\main'
if (Test-Path $OutDir) { Remove-Item $OutDir -Recurse -Force -Confirm:$false }
New-Item -ItemType Directory -Force $OutDir, "$OutDir\gen", "$OutDir\classes", "$OutDir\dex" | Out-Null

# The Gradle build takes the package from `namespace`; aapt2 needs it in the manifest.
$manifest = Join-Path $OutDir 'AndroidManifest.xml'
$text = [IO.File]::ReadAllText((Join-Path $src 'AndroidManifest.xml'))
$text = $text.Replace('<manifest xmlns:android', "<manifest package=`"$package`" xmlns:android")
[IO.File]::WriteAllText($manifest, $text, (New-Object Text.UTF8Encoding($false)))

Write-Host '[1/5] resources'
Invoke-Tool "$buildTools\aapt2.exe" @('compile', '--dir', "$src\res", '-o', "$OutDir\res.zip")
Invoke-Tool "$buildTools\aapt2.exe" @('link', '-o', "$OutDir\base.apk", '-I', $platform,
    '--manifest', $manifest, '--java', "$OutDir\gen",
    '--min-sdk-version', $minSdk, '--target-sdk-version', $targetSdk,
    '--version-code', $versionCode, '--version-name', $versionName,
    '-0', 'arsc', "$OutDir\res.zip")

Write-Host '[2/5] javac'
$sources = @(Get-ChildItem "$src\java", "$OutDir\gen" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
Invoke-Tool $javac (@('-encoding', 'UTF-8', '-source', '8', '-target', '8', '-Xlint:-options',
    '-bootclasspath', "$platform;$buildTools\core-lambda-stubs.jar",
    '-d', "$OutDir\classes") + $sources)

Write-Host '[3/5] dex'
Invoke-Tool $jar @('cf', "$OutDir\classes.jar", '-C', "$OutDir\classes", '.')
Invoke-Tool "$buildTools\d8.bat" @('--release', '--lib', $platform, '--min-api', $minSdk,
    '--output', "$OutDir\dex", "$OutDir\classes.jar")

Write-Host '[4/5] package'
Copy-Item "$OutDir\dex\classes.dex" "$OutDir\classes.dex"
Push-Location $OutDir
try {
    Invoke-Tool "$buildTools\aapt.exe" @('add', 'base.apk', 'classes.dex')
} finally {
    Pop-Location
}
Invoke-Tool "$buildTools\zipalign.exe" @('-f', '-p', '4', "$OutDir\base.apk", "$OutDir\aligned.apk")

Write-Host '[5/5] sign'
if (-not (Test-Path $Keystore)) {
    New-Item -ItemType Directory -Force (Split-Path $Keystore) | Out-Null
    Invoke-Tool $keytool @('-genkeypair', '-keystore', $Keystore, '-storepass', 'android',
        '-keypass', 'android', '-alias', 'androiddebugkey', '-keyalg', 'RSA', '-keysize', '2048',
        '-validity', '10000', '-dname', 'CN=Android Debug,O=Android,C=US')
}
$apk = Join-Path $PSScriptRoot 'LdacLock.apk'
Invoke-Tool "$buildTools\apksigner.bat" @('sign', '--ks', $Keystore, '--ks-pass', 'pass:android',
    '--key-pass', 'pass:android', '--ks-key-alias', 'androiddebugkey', '--out', $apk, "$OutDir\aligned.apk")
Invoke-Tool "$buildTools\apksigner.bat" @('verify', $apk)
Remove-Item "$apk.idsig" -ErrorAction SilentlyContinue -Confirm:$false

Write-Host "Built $apk ($([math]::Round((Get-Item $apk).Length / 1KB)) KB)"
