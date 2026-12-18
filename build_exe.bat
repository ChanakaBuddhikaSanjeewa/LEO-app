@echo off
cd /d "%~dp0"
echo Installing PyInstaller if needed...
python -m pip install pyinstaller --quiet
echo Building standalone LEO.exe ...
python -m PyInstaller --noconfirm --onefile --windowed --name "LEO" ^
  --icon "assets\leo_icon.ico" ^
  --add-data "web;web" ^
  --add-data "assets;assets" ^
  --hidden-import "edge_tts" ^
  --hidden-import "segno" ^
  --hidden-import "cryptography" ^
  --hidden-import "pywebview" ^
  --hidden-import "google.genai" ^
  main.py
echo Done! Check dist\LEO.exe
pause
