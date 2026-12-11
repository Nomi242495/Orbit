$ErrorActionPreference = 'Stop'
$version = '8.9'
$homeDir = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { Join-Path $env:USERPROFILE '.gradle' }
$cache = Join-Path $homeDir 'orbit-bootstrap'
$exe = Join-Path $cache "gradle-$version\bin\gradle.bat"
if (!(Test-Path $exe)) {
    New-Item -ItemType Directory -Force -Path $cache | Out-Null
    $url = "https://services.gradle.org/distributions/gradle-$version-bin.zip"
    $zip = Join-Path $cache "gradle-$version-bin.zip"
    $sha = "$zip.sha256"
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    Invoke-WebRequest -UseBasicParsing -Uri "$url.sha256" -OutFile $sha
    Invoke-WebRequest -UseBasicParsing -Uri $url -OutFile $zip
    $expected = (Get-Content $sha -Raw).Trim().Split(' ')[0]
    if ((Get-FileHash -Algorithm SHA256 $zip).Hash -ne $expected) { throw 'Gradle checksum mismatch' }
    Expand-Archive -Path $zip -DestinationPath $cache -Force
    Remove-Item $zip,$sha
}
if (!(Test-Path $exe)) { throw 'Gradle installation incomplete' }
