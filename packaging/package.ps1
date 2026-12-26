# Build Skrib for Windows: jar + frozen worker -> jpackage app image (+ zip; + installer if WiX 3 is installed).
#   powershell -ExecutionPolicy Bypass -File packaging\package.ps1 [-SkipWorker] [-Installer]
param([switch]$SkipWorker, [switch]$Installer)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Push-Location $root
try {
  $version = ([xml](Get-Content pom.xml)).project.version
  Write-Host "== Skrib $version"
  & .\mvnw.cmd -q -B clean package
  if ($LASTEXITCODE -ne 0) { throw 'maven build/tests failed' }
  if (-not $SkipWorker) { & powershell -ExecutionPolicy Bypass -File packaging\build-worker.ps1; if ($LASTEXITCODE -ne 0) { throw 'worker build failed' } }
  $workerDist = Join-Path $root 'gesture-worker\dist\skrib-worker'
  if (-not (Test-Path "$workerDist\skrib-worker.exe")) { throw "frozen worker missing: $workerDist" }

  $stage = Join-Path $root 'target\jpackage-input'
  Remove-Item -Recurse -Force $stage -ErrorAction SilentlyContinue
  New-Item -ItemType Directory $stage | Out-Null
  Copy-Item "target\skrib-$version.jar" $stage
  Copy-Item -Recurse target\lib "$stage\lib"
  $py = Join-Path $root 'gesture-worker\.venv\Scripts\python.exe'
  & $py packaging\make_icon.py src\images\icon.png target\skrib.ico

  $dist = Join-Path $root 'dist'
  Remove-Item -Recurse -Force "$dist\Skrib" -ErrorAction SilentlyContinue
  $common = @('--name','Skrib','--app-version',$version,'--vendor','Skrib','--icon','target\skrib.ico',
              '--input',$stage,'--main-jar',"skrib-$version.jar",'--main-class','application.Launcher',
              '--java-options','-Xmx512m','--app-content',$workerDist,'--dest',$dist)
  & jpackage --type app-image @common
  if ($LASTEXITCODE -ne 0) { throw 'jpackage app-image failed' }
  $zip = Join-Path $dist "Skrib-$version-windows-x64.zip"
  Remove-Item -Force $zip -ErrorAction SilentlyContinue
  Compress-Archive -Path "$dist\Skrib" -DestinationPath $zip
  $hash = (Get-FileHash $zip -Algorithm SHA256).Hash
  "$hash  $(Split-Path -Leaf $zip)" | Out-File -Encoding ascii "$zip.sha256"
  Write-Host "app image: $dist\Skrib\Skrib.exe"
  Write-Host "zip:       $zip ($([math]::Round((Get-Item $zip).Length/1MB)) MB) sha256 $hash"

  if ($Installer) {
    if (-not (Get-Command candle.exe -ErrorAction SilentlyContinue)) { throw 'WiX 3.x (candle.exe/light.exe) not on PATH; required by jpackage for .exe/.msi' }
    & jpackage --type exe @common --win-menu --win-shortcut --win-dir-chooser --win-per-user-install `
        --win-upgrade-uuid 6f1d3b5e-8c1a-4c55-9d0e-2b7c5a3e9f10
    if ($LASTEXITCODE -ne 0) { throw 'jpackage installer failed' }
  }
} finally { Pop-Location }
