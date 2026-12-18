$ErrorActionPreference = "Stop"

Write-Host "===============================================" -ForegroundColor Cyan
Write-Host "   LEO - Personal AI Agent Windows Installer   " -ForegroundColor Cyan
Write-Host "===============================================" -ForegroundColor Cyan

$SourceDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$InstallRoot = Join-Path $env:LOCALAPPDATA "LEO_AI"
$AppDir = Join-Path $InstallRoot "app"
$VenvDir = Join-Path $InstallRoot "venv"

# 1. Verify Python
$PythonCmd = Get-Command python -ErrorAction SilentlyContinue
if (-not $PythonCmd) {
    Write-Host "[ERROR] Python 3.10+ was not found in PATH. Please install Python from python.org first." -ForegroundColor Red
    exit 1
}
Write-Host "[1/5] Found Python: $($PythonCmd.Source)" -ForegroundColor Green

# 2. Copy application files to %LOCALAPPDATA%\LEO_AI\app
Write-Host "[2/5] Installing LEO files to $AppDir ..." -ForegroundColor Yellow
New-Item -ItemType Directory -Force -Path $AppDir | Out-Null
foreach ($folder in @("leo_core", "web", "assets")) {
    $src = Join-Path $SourceDir $folder
    $dst = Join-Path $AppDir $folder
    if (Test-Path $dst) { Remove-Item -Recurse -Force $dst }
    Copy-Item -Recurse -Force $src $dst
}
foreach ($file in @("main.py", "server.py", "requirements.txt")) {
    Copy-Item -Force (Join-Path $SourceDir $file) (Join-Path $AppDir $file)
}

# 3. Create isolated venv (reusing system site-packages for speed) and install packages
Write-Host "[3/5] Setting up Python environment & dependencies..." -ForegroundColor Yellow
if (-not (Test-Path $VenvDir)) {
    & python -m venv --system-site-packages $VenvDir
}
$VenvPython = Join-Path $VenvDir "Scripts\python.exe"
$VenvPythonW = Join-Path $VenvDir "Scripts\pythonw.exe"
if (-not (Test-Path $VenvPythonW)) { $VenvPythonW = $VenvPython }

& $VenvPython -m pip install --upgrade pip --quiet
& $VenvPython -m pip install -r (Join-Path $AppDir "requirements.txt") --quiet

# 4. Create Desktop and Start Menu shortcuts
Write-Host "[4/5] Creating Desktop & Start Menu shortcuts..." -ForegroundColor Yellow
$WshShell = New-Object -ComObject WScript.Shell
$IconPath = Join-Path $AppDir "assets\leo_icon.ico"
$MainScript = Join-Path $AppDir "main.py"

$DesktopShortcutPath = Join-Path ([Environment]::GetFolderPath("Desktop")) "LEO AI Agent.lnk"
$Shortcut = $WshShell.CreateShortcut($DesktopShortcutPath)
$Shortcut.TargetPath = $VenvPythonW
$Shortcut.Arguments = "`"$MainScript`""
$Shortcut.WorkingDirectory = $AppDir
$Shortcut.IconLocation = $IconPath
$Shortcut.Description = "LEO - Personal Holographic AI Agent"
$Shortcut.Save()

$StartMenuDir = Join-Path $env:APPDATA "Microsoft\Windows\Start Menu\Programs"
$StartShortcutPath = Join-Path $StartMenuDir "LEO AI Agent.lnk"
$StartShortcut = $WshShell.CreateShortcut($StartShortcutPath)
$StartShortcut.TargetPath = $VenvPythonW
$StartShortcut.Arguments = "`"$MainScript`""
$StartShortcut.WorkingDirectory = $AppDir
$StartShortcut.IconLocation = $IconPath
$StartShortcut.Description = "LEO - Personal Holographic AI Agent"
$StartShortcut.Save()

Write-Host "[5/5] Installation complete!" -ForegroundColor Green
Write-Host "  - App Folder : $AppDir"
Write-Host "  - Desktop    : $DesktopShortcutPath"
Write-Host "  - Start Menu : $StartShortcutPath"
Write-Host ""
Write-Host "Launching LEO AI Agent..." -ForegroundColor Cyan
Start-Process -FilePath $VenvPythonW -ArgumentList "`"$MainScript`"" -WorkingDirectory $AppDir
