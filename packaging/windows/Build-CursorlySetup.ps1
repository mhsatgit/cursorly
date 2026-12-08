param(
    [string] $PythonExe = 'python',
    [Parameter(Mandatory)] [string] $IsccPath,
    [string] $Wheelhouse
)

$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..\..')).Path
$compiler = (Get-Item -LiteralPath $IsccPath).FullName
$version = & $PythonExe -I -c 'import sys, sysconfig, tomllib; assert sys.version_info[:2] == (3, 13) and sysconfig.get_platform() == "win-amd64"; print(tomllib.load(open(sys.argv[1], "rb"))["project"]["version"])' (Join-Path $repo 'pyproject.toml')
if ($LASTEXITCODE -ne 0) { throw 'The Windows installer build requires x64 CPython 3.13.' }

$work = (New-Item -ItemType Directory -Path (Join-Path $repo 'build\windows') -Force).FullName
$release = (New-Item -ItemType Directory -Path (Join-Path $repo 'dist\windows') -Force).FullName
$venv = Join-Path $work 'venv'
$python = Join-Path $venv 'Scripts\python.exe'
if (!(Test-Path -LiteralPath $python -PathType Leaf)) {
    & $PythonExe -I -m venv $venv
    if ($LASTEXITCODE -ne 0) { throw 'Could not create the packaging environment.' }
}

$pipArgs = @('--disable-pip-version-check', '--no-cache-dir', '--only-binary=:all:')
if ($Wheelhouse) { $pipArgs += @('--no-index', '--find-links', (Resolve-Path -LiteralPath $Wheelhouse).Path) }
& $python -I -m pip install @pipArgs -r (Join-Path $PSScriptRoot 'requirements-build.txt')
if ($LASTEXITCODE -ne 0) { throw 'Could not install the pinned packaging dependencies.' }
& $python -I -m pip check
if ($LASTEXITCODE -ne 0) { throw 'The packaging environment has dependency conflicts.' }

Push-Location -LiteralPath $repo
try {
    & $python -B -m unittest discover tests -v
    if ($LASTEXITCODE -ne 0) { throw 'Cursorly unit tests failed.' }

    $previousConfigDir = $env:PYINSTALLER_CONFIG_DIR
    $env:PYINSTALLER_CONFIG_DIR = Join-Path $work 'cache'
    try {
        $frozen = Join-Path $work 'frozen'
        & $python -I -m PyInstaller --noconfirm --workpath (Join-Path $work 'pyinstaller') --distpath $frozen (Join-Path $PSScriptRoot 'Cursorly.spec')
        if ($LASTEXITCODE -ne 0) { throw 'PyInstaller failed to freeze the Cursorly host.' }
    } finally {
        $env:PYINSTALLER_CONFIG_DIR = $previousConfigDir
    }
} finally {
    Pop-Location
}

$payload = Join-Path $frozen 'Cursorly'
& $compiler "/DAppVersion=$version" "/DPayloadDir=$payload" "/DOutputDir=$work" (Join-Path $PSScriptRoot 'Cursorly.iss')
if ($LASTEXITCODE -ne 0) { throw 'Inno Setup failed to compile the installer.' }

$setup = Get-Item -LiteralPath (Join-Path $work 'Cursorly-Setup-x64.exe')
if ($setup.Length -gt 50000000) {
    throw "The installer is $($setup.Length) bytes and exceeds the 50,000,000-byte limit."
}

$savedSetup = Join-Path $release $setup.Name
Copy-Item -LiteralPath $setup.FullName -Destination $savedSetup -Force
$sha256 = (Get-FileHash -LiteralPath $savedSetup -Algorithm SHA256).Hash.ToLowerInvariant()
Set-Content -LiteralPath "$savedSetup.sha256" -Value "$sha256  $($setup.Name)" -Encoding ascii
Write-Host "Built $savedSetup ($($setup.Length) bytes)"
