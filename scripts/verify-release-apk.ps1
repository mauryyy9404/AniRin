# Local inspection only. Compatible with Windows PowerShell 5.1; uses the existing Android SDK.
param(
    [Parameter(Mandatory = $true)][string]$Apk,
    [string]$Sdk,
    [switch]$Tv,
    [ValidatePattern('^[0-9a-fA-F]{64}$')]
    [string]$ExpectedCertificate = '8084f0e0430f625eb375a1a5c10fb7f43592be851fe5839df818656f64d18589'
)
$ErrorActionPreference = 'Stop'

function Invoke-NativeCheck {
    param([string]$Executable, [string[]]$ArgumentList)
    $ErrorActionPreference = 'Continue'
    $output = & $Executable @ArgumentList 2>&1 | ForEach-Object { $_.ToString() }
    if ($LASTEXITCODE -ne 0) {
        # Signing-tool output may contain certificate subject details. Do not echo it.
        throw ('Verification failed in {0}, exit {1}' -f [IO.Path]::GetFileName($Executable), $LASTEXITCODE)
    }
    return ($output -join "`n")
}

function Test-TrueAttribute {
    param([string]$Value)
    return $Value.Trim() -eq 'true' -or $Value -match '0xffffffff\b'
}

function Read-PackagedXml {
    param([string]$Attribute)
    if ($attributes[$Attribute] -notmatch '^@(0x[0-9a-fA-F]+)\s*$') {
        throw "Release manifest does not reference an XML resource for $Attribute"
    }
    $resourceId = [regex]::Escape($Matches[1])
    $paths = [regex]::Matches($resources,
        "(?m)^\s*resource $resourceId xml/[^\r\n]+\r?\n\s*\(\) \(file\) (\S+) type=XML")
    if ($paths.Count -ne 1) { throw "Packaged XML for $Attribute could not be resolved" }
    return Invoke-NativeCheck -Executable $aapt -ArgumentList @(
        'dump', 'xmltree', '--file', $paths[0].Groups[1].Value, $apkPath
    )
}

function Assert-BackupExclusions {
    param([string]$Xml, [string[]]$Domains, [string]$Section)
    if ($Xml -match '(?m)^\s*E: include\b') { throw "Unexpected backup inclusion in $Section" }
    $excluded = [regex]::Matches($Xml,
        '(?m)^\s*E: exclude\b[^\r\n]*\r?\n\s*A: domain="([^"]+)"[^\r\n]*\r?\n\s*A: path="\."')
    $excludedDomains = @($excluded | ForEach-Object { $_.Groups[1].Value })
    foreach ($domain in $Domains) {
        if ($domain -notin $excludedDomains) { throw "Missing full $domain exclusion in $Section" }
    }
}

try {
    $apkPath = (Resolve-Path -LiteralPath $Apk).Path
    if ([IO.Path]::GetExtension($apkPath) -ne '.apk') { throw 'Pass an APK file' }
    if (-not $Sdk) { $Sdk = $env:ANDROID_SDK_ROOT }
    if (-not $Sdk) { $Sdk = $env:ANDROID_HOME }
    if (-not $Sdk) {
        $properties = Join-Path (Split-Path -Parent $PSScriptRoot) 'local.properties'
        foreach ($line in Get-Content -LiteralPath $properties) {
            if ($line.StartsWith('sdk.dir=')) {
                $Sdk = $line.Substring(8).Replace('\:', ':').Replace('\\', '\')
                break
            }
        }
    }
    if (-not $Sdk) { throw 'Android SDK not found; pass -Sdk' }
    $buildTools = Get-ChildItem -LiteralPath (Join-Path $Sdk 'build-tools') -Directory |
        Where-Object { $_.Name -match '^\d+(\.\d+)*$' } |
        Sort-Object { [version]$_.Name } -Descending |
        Where-Object { (Test-Path -LiteralPath (Join-Path $_.FullName 'aapt2.exe')) -and
            (Test-Path -LiteralPath (Join-Path $_.FullName 'lib/apksigner.jar')) } |
        Select-Object -First 1
    if (-not $buildTools) { throw 'SDK build-tools with aapt2 and apksigner are required' }
    $java = (Get-Command java -ErrorAction Stop).Source
    $aapt = Join-Path $buildTools.FullName 'aapt2.exe'
    $signer = Join-Path $buildTools.FullName 'lib/apksigner.jar'
    $signed = Invoke-NativeCheck -Executable $java -ArgumentList @('-jar', $signer, 'verify', '--verbose', '--print-certs', $apkPath)
    if ($signed -match '(?im)certificate DN:.*\bCN=Android Debug\b') {
        throw 'APK is signed with an Android debug certificate'
    }
    if ($signed -notmatch '(?im)Signer #1 certificate SHA-256 digest:\s*([0-9a-f]+)') {
        throw 'Release signing certificate could not be verified'
    }
    $certificate = $Matches[1].ToLowerInvariant()
    if ($certificate -ne $ExpectedCertificate.ToLowerInvariant()) {
        throw 'APK signer does not match the trusted AniZen release certificate'
    }
    $badging = Invoke-NativeCheck -Executable $aapt -ArgumentList @('dump', 'badging', $apkPath)
    if ($badging -notmatch "package: name='com\.anizen'") { throw 'Not an AniZen release APK' }
    if ($badging.Contains('application-debuggable')) { throw 'APK permits debugging' }
    $unexpectedPermissions = @(
        'MANAGE_EXTERNAL_STORAGE', 'QUERY_ALL_PACKAGES', 'REQUEST_INSTALL_PACKAGES',
        'READ_CONTACTS', 'READ_SMS', 'SEND_SMS', 'READ_CALL_LOG', 'CAMERA', 'RECORD_AUDIO',
        'ACCESS_FINE_LOCATION', 'ACCESS_COARSE_LOCATION'
    )
    foreach ($permission in $unexpectedPermissions) {
        if ($badging.Contains("name='android.permission.$permission'")) {
            throw "Unexpected permission requires review: $permission"
        }
    }
    $tree = Invoke-NativeCheck -Executable $aapt -ArgumentList @('dump', 'xmltree', '--file', 'AndroidManifest.xml', $apkPath)
    $attributes = @{}
    $inApplication = $false
    foreach ($line in $tree -split "`n") {
        if (-not $inApplication) {
            if ($line -match '^\s*E: application\b') { $inApplication = $true }
            continue
        }
        if ($line -match '^\s*E:') { break }
        if ($line -match 'A: (?:android|http://schemas.android.com/apk/res/android):(\w+)(?:\([^)]*\))?=(.*)') {
            $attributes[$Matches[1]] = $Matches[2]
        }
    }
    if (-not $inApplication) { throw 'Application manifest entry missing' }
    foreach ($name in @('allowBackup', 'usesCleartextTraffic', 'networkSecurityConfig', 'fullBackupContent', 'dataExtractionRules')) {
        if (-not $attributes.ContainsKey($name)) { throw "Required release protection missing: $name" }
    }
    foreach ($name in @('debuggable', 'testOnly', 'allowBackup', 'usesCleartextTraffic')) {
        if ($attributes.ContainsKey($name) -and (Test-TrueAttribute $attributes[$name])) {
            throw "Unsafe release manifest flag: $name"
        }
    }
    $resources = Invoke-NativeCheck -Executable $aapt -ArgumentList @('dump', 'resources', $apkPath)
    $networkLines = (Read-PackagedXml 'networkSecurityConfig') -split "`n" | ForEach-Object {
        $_.Trim() -replace ' \(line=\d+\)$', ''
    }
    $expectedNetwork = @(
        'E: network-security-config', 'E: base-config', 'A: cleartextTrafficPermitted=false',
        'E: domain-config', 'A: cleartextTrafficPermitted=true', 'E: domain',
        'A: includeSubdomains=false', "T: '127.0.0.1'"
    )
    if (($networkLines -join "`n") -cne ($expectedNetwork -join "`n")) {
        throw 'Release network rules differ from the expected loopback-only cleartext exception'
    }
    $backupDomains = @('root', 'file', 'database', 'sharedpref', 'external')
    $legacyBackup = Read-PackagedXml 'fullBackupContent'
    if ($legacyBackup -notmatch '(?m)^E: full-backup-content\b') { throw 'Invalid legacy backup rules' }
    Assert-BackupExclusions $legacyBackup $backupDomains 'legacy backup'
    $backupDomains += @('device_root', 'device_file', 'device_database', 'device_sharedpref')
    $backupXml = Read-PackagedXml 'dataExtractionRules'
    if ($backupXml -notmatch '(?ms)^E: data-extraction-rules[^\r\n]*\r?\n\s*E: cloud-backup[^\r\n]*\r?\n(.*?)^\s*E: device-transfer[^\r\n]*\r?\n(.*)\z') {
        throw 'Missing cloud backup or device transfer policy'
    }
    $cloudBackup = $Matches[1]
    $deviceTransfer = $Matches[2]
    Assert-BackupExclusions $cloudBackup $backupDomains 'cloud backup'
    Assert-BackupExclusions $deviceTransfer $backupDomains 'device transfer'
    if ($tree -match 'TorrentExperimentActivity|:torrent_experiment') {
        throw 'The debug-only torrent experiment is present in Release'
    }
    $torrentProvider = [regex]::Matches($tree, '(?m)^([ \t]*)E: provider\b[^\r\n]*(?:\r?\n\1[ \t]+[^\r\n]*)*') |
        Where-Object { $_.Value -match '\.torrentworker\b' } | Select-Object -First 1
    if (-not $torrentProvider -or $torrentProvider.Value -notmatch ':torrent_worker' -or
        $torrentProvider.Value -notmatch 'android:exported[^\r\n]*=(?:\(type 0x12\))?(?:false|0x0)\b') {
        throw 'The torrent worker must run in a private process and stay unexported'
    }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $archive = [IO.Compression.ZipFile]::OpenRead($apkPath)
    try {
        $hasArm64 = $null -ne ($archive.Entries | Where-Object { $_.FullName -like 'lib/arm64-v8a/*' } | Select-Object -First 1)
        $engine = $archive.GetEntry('lib/arm64-v8a/libengine.so')
        if ($hasArm64 -and (-not $engine -or -not $archive.GetEntry('assets/torrent-engine-licenses/MPL-2.0.txt'))) {
            throw 'ARM64 APK is missing the torrent engine or its license'
        }
        $allowedEngines = @('lib/arm64-v8a/libengine.so')
        if ($Tv) {
            $allowedEngines += 'lib/armeabi-v7a/libengine.so'
            $hasArmv7 = $null -ne ($archive.Entries | Where-Object { $_.FullName -like 'lib/armeabi-v7a/*' } | Select-Object -First 1)
            $armv7Engine = $archive.GetEntry('lib/armeabi-v7a/libengine.so')
            if ($hasArmv7) {
                if (-not $armv7Engine -or -not $archive.GetEntry('assets/torrent-engine-licenses/MPL-2.0.txt')) {
                    throw 'ARMv7 TV APK is missing the torrent engine or its license'
                }
                $stream = $armv7Engine.Open()
                try { $armv7Hash = (Get-FileHash -InputStream $stream -Algorithm SHA256).Hash }
                finally { $stream.Dispose() }
                if ($armv7Hash -ne '44077507D60DE24BBDCA3B35AA1F903637C4EF20AC3670D99A43F2C4D6CA20BE') {
                    throw 'ARMv7 TV torrent engine does not match the tested binary'
                }
            }
        }
        $unexpectedEngine = $archive.Entries | Where-Object {
            $_.FullName -like 'lib/*/libengine.so' -and $_.FullName -notin $allowedEngines
        } | Select-Object -First 1
        if ($unexpectedEngine) { throw 'The torrent engine is bundled for an unsupported ABI' }
        foreach ($entry in $archive.Entries) {
            $baseName = [IO.Path]::GetFileName($entry.FullName).ToLowerInvariant()
            $extension = [IO.Path]::GetExtension($baseName)
            if ($baseName -in @('keystore.properties', 'publisher.properties', 'local.properties', 'gradle.properties', '.env') -or
                $baseName.StartsWith('.env.') -or $extension -in @('.jks', '.keystore', '.p12', '.pfx', '.key')) {
                throw ('Private developer material bundled in APK: ' + $entry.FullName)
            }
            if ($entry.FullName -match '^(assets/|res/raw/)' -and $entry.Length -le 1048576) {
                $reader = New-Object IO.StreamReader($entry.Open())
                try { $text = $reader.ReadToEnd() } finally { $reader.Dispose() }
                if ($text -match '-----BEGIN (?:[A-Z0-9]+ )*PRIVATE KEY-----') {
                    throw ('Private key bundled in APK: ' + $entry.FullName)
                }
            }
        }
    } finally { $archive.Dispose() }
    $hash = (Get-FileHash -LiteralPath $apkPath -Algorithm SHA256).Hash.ToLowerInvariant()
    Write-Output 'PASS: release signature, manifest, permissions, torrent packaging and private-material checks'
    Write-Output "APK SHA-256: $hash"
    Write-Output "Signing certificate SHA-256: $certificate"
    Write-Output 'This check is not a complete vulnerability audit or a playback test.'
    exit 0
} catch {
    Write-Error ('REJECTED: ' + $_.Exception.Message) -ErrorAction Continue
    exit 1
}
