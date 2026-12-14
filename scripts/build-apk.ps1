param(
    [Parameter(Mandatory = $false, Position = 0)]
    [string]$InputApk,

    [Parameter(Mandatory = $false, Position = 1)]
    [string]$OutputApk,

    [Parameter(Mandatory = $false, Position = 2)]
    [string]$Keystore,

    [Parameter(Mandatory = $false)]
    [string]$BuildToolsDir,

    [switch]$Help
)

$ErrorActionPreference = "Stop"

function Show-Usage {
    Write-Host "Usage: .\scripts\build-apk.ps1 -InputApk <stock-spotify-9.2.8.2987.apk> [-OutputApk <out.apk>] [-Keystore <keystore.jks>] [-BuildToolsDir <dir>]"
    Write-Host ""
    Write-Host "Builds spotify-uncensor.rve, injects it into stock Spotify APK (target: 9.2.8.2987 / 149442989),"
    Write-Host "zipaligns and signs the final APK into dist\ by default."
}

if ($Help -or [string]::IsNullOrWhiteSpace($InputApk)) {
    Show-Usage
    if ($Help) { exit 0 } else { exit 1 }
}

function Resolve-CallerPath {
    param([string]$PathValue, [switch]$MustExist)
    if ($MustExist) {
        return (Resolve-Path -LiteralPath $PathValue).Path
    }
    if ([System.IO.Path]::IsPathRooted($PathValue)) {
        return [System.IO.Path]::GetFullPath($PathValue)
    }
    return [System.IO.Path]::GetFullPath((Join-Path (Get-Location).Path $PathValue))
}

function Read-LocalPropertiesSdkDir {
    param([string]$RepoRoot)
    $propsPath = Join-Path $RepoRoot "local.properties"
    if (-not (Test-Path -LiteralPath $propsPath)) { return $null }
    foreach ($line in [System.IO.File]::ReadAllLines($propsPath)) {
        if ($line -match '^\s*sdk\.dir=(.+)$') {
            $raw = $Matches[1].Trim()
            $raw = $raw.Replace('\:', ':').Replace('\\', '\')
            return $raw
        }
    }
    return $null
}

function Compare-VersionDirDesc {
    param([System.IO.DirectoryInfo]$A, [System.IO.DirectoryInfo]$B)
    $pa = [regex]::Matches($A.Name, '\d+') | ForEach-Object { [int]$_.Value }
    $pb = [regex]::Matches($B.Name, '\d+') | ForEach-Object { [int]$_.Value }
    $max = [Math]::Max($pa.Count, $pb.Count)
    for ($i = 0; $i -lt $max; $i++) {
        $va = if ($i -lt $pa.Count) { $pa[$i] } else { 0 }
        $vb = if ($i -lt $pb.Count) { $pb[$i] } else { 0 }
        if ($va -ne $vb) { return $vb.CompareTo($va) }
    }
    return $B.Name.CompareTo($A.Name)
}

function Find-SdkDir {
    param([string]$RepoRoot)
    $candidates = New-Object System.Collections.Generic.List[string]
    $localToolchainSdk = Join-Path $RepoRoot ".toolchain\android-sdk"
    if (Test-Path -LiteralPath $localToolchainSdk -PathType Container) { $candidates.Add($localToolchainSdk) }
    if (-not [string]::IsNullOrWhiteSpace($env:ANDROID_HOME)) { $candidates.Add($env:ANDROID_HOME) }
    if (-not [string]::IsNullOrWhiteSpace($env:ANDROID_SDK_ROOT)) { $candidates.Add($env:ANDROID_SDK_ROOT) }
    $propsSdk = Read-LocalPropertiesSdkDir -RepoRoot $RepoRoot
    if (-not [string]::IsNullOrWhiteSpace($propsSdk)) { $candidates.Add($propsSdk) }
    if (-not [string]::IsNullOrWhiteSpace($env:LOCALAPPDATA)) {
        $candidates.Add((Join-Path $env:LOCALAPPDATA "Android\Sdk"))
    }
    foreach ($dir in $candidates) {
        if (Test-Path -LiteralPath $dir -PathType Container) {
            return (Resolve-Path -LiteralPath $dir).Path
        }
    }
    return $null
}

function Test-BuildToolsComplete {
    param([string]$Dir)
    if (-not (Test-Path -LiteralPath $Dir -PathType Container)) { return $false }
    return (Test-Path -LiteralPath (Join-Path $Dir "d8.bat") -PathType Leaf) -and
           (Test-Path -LiteralPath (Join-Path $Dir "zipalign.exe") -PathType Leaf) -and
           (Test-Path -LiteralPath (Join-Path $Dir "apksigner.bat") -PathType Leaf)
}

function Find-BuildToolsDir {
    param([string]$SdkDir)
    $preferred = Join-Path $SdkDir "build-tools\35.0.0"
    if (Test-BuildToolsComplete -Dir $preferred) { return $preferred }
    $btRoot = Join-Path $SdkDir "build-tools"
    if (-not (Test-Path -LiteralPath $btRoot -PathType Container)) { return $null }
    $dirs = Get-ChildItem -LiteralPath $btRoot -Directory | Where-Object { Test-BuildToolsComplete -Dir $_.FullName }
    $sorted = $dirs | Sort-Object {
        $nums = [regex]::Matches($_.Name, '\d+') | ForEach-Object { [int]$_.Value }
        $p0 = if ($nums.Count -gt 0) { $nums[0] } else { 0 }
        $p1 = if ($nums.Count -gt 1) { $nums[1] } else { 0 }
        $p2 = if ($nums.Count -gt 2) { $nums[2] } else { 0 }
        ($p0 * 1000000L) + ($p1 * 1000L) + $p2
    } -Descending
    $first = $sorted | Select-Object -First 1
    if ($null -ne $first) { return $first.FullName }
    return $null
}

function Find-PlatformJar {
    param([string]$SdkDir)
    $preferred = Join-Path $SdkDir "platforms\android-35\android.jar"
    if (Test-Path -LiteralPath $preferred -PathType Leaf) { return $preferred }
    $platformsRoot = Join-Path $SdkDir "platforms"
    if (-not (Test-Path -LiteralPath $platformsRoot -PathType Container)) { return $null }
    $dirs = Get-ChildItem -LiteralPath $platformsRoot -Directory -Filter "android-*" | Where-Object {
        Test-Path -LiteralPath (Join-Path $_.FullName "android.jar") -PathType Leaf
    } | Sort-Object {
        $m = [regex]::Match($_.Name, 'android-(\d+)')
        if ($m.Success) { [int]$m.Groups[1].Value } else { 0 }
    } -Descending
    $first = $dirs | Select-Object -First 1
    if ($null -ne $first) { return (Join-Path $first.FullName "android.jar") }
    return $null
}

$RepoRoot = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot "..")).Path
$resolvedInputApk = Resolve-CallerPath -PathValue $InputApk -MustExist

$distDir = Join-Path $RepoRoot "dist"
if ([string]::IsNullOrWhiteSpace($OutputApk)) {
    $resolvedOutputApk = Join-Path $distDir "com.spotify.music-9.2.8.2987-uncensored-signed.apk"
} else {
    $resolvedOutputApk = Resolve-CallerPath -PathValue $OutputApk
}

if ([string]::IsNullOrWhiteSpace($Keystore)) {
    $resolvedKeystore = Join-Path $distDir "spotify-uncensor-debug.keystore"
} else {
    $resolvedKeystore = Resolve-CallerPath -PathValue $Keystore
}

$resolvedExplicitBuildTools = $null
if (-not [string]::IsNullOrWhiteSpace($BuildToolsDir)) {
    $resolvedExplicitBuildTools = Resolve-CallerPath -PathValue $BuildToolsDir -MustExist
}

Push-Location $RepoRoot
try {
    $toolchainEnv = Join-Path $RepoRoot ".toolchain\env.ps1"
    if (Test-Path -LiteralPath $toolchainEnv -PathType Leaf) {
        . $toolchainEnv
    }

    $javaExe = $null
    if (-not [string]::IsNullOrWhiteSpace($env:JAVA_HOME)) {
        $candidate = Join-Path $env:JAVA_HOME "bin\java.exe"
        if (Test-Path -LiteralPath $candidate -PathType Leaf) { $javaExe = $candidate }
    }
    if ($null -eq $javaExe) {
        $cmdJava = Get-Command java -ErrorAction SilentlyContinue
        if ($null -ne $cmdJava) { $javaExe = $cmdJava.Source }
    }
    if ($null -eq $javaExe) {
        throw "JDK 17+ is required, but java.exe was not found. Install JDK 17+ and set JAVA_HOME."
    }

    $prevErrPref = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    $javaVerOutput = & $javaExe -version 2>&1 | Out-String
    $ErrorActionPreference = $prevErrPref
    if ($javaVerOutput -match '"(\d+)(?:\.(\d+))?') {
        $major = [int]$Matches[1]
        if ($major -eq 1 -and $Matches[2]) { $major = [int]$Matches[2] }
        if ($major -lt 17) {
            throw "JDK 17+ is required (detected: $($javaVerOutput.Trim()))."
        }
    }

    $sdkDir = Find-SdkDir -RepoRoot $RepoRoot
    if ($null -eq $sdkDir) {
        throw "Android SDK not found. Install platforms;android-35 and build-tools;35.0.0 via sdkmanager, then set ANDROID_HOME."
    }
    if ([string]::IsNullOrWhiteSpace($env:ANDROID_HOME)) { $env:ANDROID_HOME = $sdkDir }
    if ([string]::IsNullOrWhiteSpace($env:ANDROID_SDK_ROOT)) { $env:ANDROID_SDK_ROOT = $sdkDir }

    $resolvedBuildTools = if ($null -ne $resolvedExplicitBuildTools) { $resolvedExplicitBuildTools } else { Find-BuildToolsDir -SdkDir $sdkDir }
    if ($null -eq $resolvedBuildTools -or -not (Test-BuildToolsComplete -Dir $resolvedBuildTools)) {
        throw "Missing Android build-tools (need d8.bat, zipalign.exe, apksigner.bat) under '$sdkDir\build-tools'. Run: sdkmanager `"build-tools;35.0.0`""
    }

    $platformJar = Find-PlatformJar -SdkDir $sdkDir
    if ($null -eq $platformJar) {
        throw "Missing Android platform android.jar under '$sdkDir\platforms'. Run: sdkmanager `"platforms;android-35`""
    }

    New-Item -ItemType Directory -Force -Path $distDir | Out-Null
    $outParent = Split-Path -Parent $resolvedOutputApk
    if (-not [string]::IsNullOrWhiteSpace($outParent)) { New-Item -ItemType Directory -Force -Path $outParent | Out-Null }
    $ksParent = Split-Path -Parent $resolvedKeystore
    if (-not [string]::IsNullOrWhiteSpace($ksParent)) { New-Item -ItemType Directory -Force -Path $ksParent | Out-Null }

    Write-Host "==> Repo root     : $RepoRoot"
    Write-Host "==> Input APK     : $resolvedInputApk"
    Write-Host "==> Output APK    : $resolvedOutputApk"
    Write-Host "==> Keystore      : $resolvedKeystore"
    Write-Host "==> Android SDK   : $sdkDir"
    Write-Host "==> Build-tools   : $resolvedBuildTools"
    Write-Host "==> Platform JAR  : $platformJar"

    $aapt2Exe = Join-Path $resolvedBuildTools "aapt2.exe"
    if (Test-Path -LiteralPath $aapt2Exe -PathType Leaf) {
        $ErrorActionPreference = "Continue"
        $badging = (& $aapt2Exe dump badging $resolvedInputApk 2>$null | Select-Object -First 1)
        $ErrorActionPreference = $prevErrPref
        if (-not [string]::IsNullOrWhiteSpace($badging)) {
            Write-Host "==> APK badging   : $badging"
            if ($badging -notmatch "name='com\.spotify\.music'") {
                Write-Warning "APK package does not look like com.spotify.music."
            }
            if ($badging -notmatch "versionCode='149442989'") {
                Write-Warning "Patch targets Spotify 9.2.8.2987 (versionCode 149442989). Continuing anyway..."
            }
        }
    }

    $gradlew = Join-Path $RepoRoot "gradlew.bat"
    Write-Host "==> [1/2] Building RVE DEX bundle..."
    & $gradlew :spotify-patch:integrations:packageRveDex --console=plain
    if ($LASTEXITCODE -ne 0) {
        throw "packageRveDex failed with exit code $LASTEXITCODE"
    }

    $rveSrc = Join-Path $RepoRoot "spotify-patch\integrations\build\libs\spotify-uncensor.rve"
    if (-not (Test-Path -LiteralPath $rveSrc -PathType Leaf)) {
        throw "Expected RVE output not found at $rveSrc"
    }
    $rveDist = Join-Path $distDir "spotify-uncensor.rve"
    Copy-Item -LiteralPath $rveSrc -Destination $rveDist -Force

    Write-Host "==> [2/2] Patching, zipaligning, and signing APK..."
    $innerArgs = @(
        "--input", ('\"' + $resolvedInputApk + '\"'),
        "--output", ('\"' + $resolvedOutputApk + '\"'),
        "--rve", ('\"' + $rveDist + '\"'),
        "--keystore", ('\"' + $resolvedKeystore + '\"'),
        "--build-tools", ('\"' + $resolvedBuildTools + '\"')
    ) -join " "

    & $gradlew :spotify-patch:apk-patcher-cli:run --console=plain "--args=$innerArgs"
    if ($LASTEXITCODE -ne 0) {
        throw "apk-patcher-cli:run failed with exit code $LASTEXITCODE"
    }

    if (-not (Test-Path -LiteralPath $resolvedOutputApk -PathType Leaf)) {
        throw "Patched APK was not created at $resolvedOutputApk"
    }

    $apkSize = (Get-Item -LiteralPath $resolvedOutputApk).Length
    Write-Host ""
    Write-Host "Build complete!"
    Write-Host "  Patched APK : $resolvedOutputApk ($apkSize bytes)"
    Write-Host "  RVE bundle  : $rveDist"
    Write-Host ""
    Write-Host "Install on device via ADB:"
    Write-Host "  adb install -r `"$resolvedOutputApk`""
    Write-Host "  (If stock Play Store Spotify is installed, uninstall it first: adb uninstall com.spotify.music)"
    Write-Host ""
    Write-Host "Verify runtime logs after launching Spotify:"
    Write-Host "  adb logcat -s SpotifyUncensor"
}
finally {
    Pop-Location
}
