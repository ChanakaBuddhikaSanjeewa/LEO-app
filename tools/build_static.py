"""Build the installable LEO web app (PWA) into ./static  -> upload that folder to any HTTPS static host.

    python tools/build_static.py
"""
import shutil
from pathlib import Path

root = Path(__file__).resolve().parent.parent
out = root / "static"
if out.exists():
    shutil.rmtree(out)
(out / "web").mkdir(parents=True)
(out / "assets").mkdir()

for name in ("styles.css", "app.js", "standalone.js"):
    shutil.copy2(root / "web" / name, out / "web" / name)
for name in ("index.html", "manifest.webmanifest"):
    shutil.copy2(root / "web" / name, out / name)
shutil.copy2(root / "pwa" / "sw.js", out / "sw.js")
for f in (root / "assets").iterdir():
    if f.suffix.lower() in (".png", ".mp4"):
        shutil.copy2(f, out / "assets" / f.name)
(out / ".nojekyll").write_text("")
print(f"Built {out}  ({sum(p.stat().st_size for p in out.rglob('*') if p.is_file()) // 1024} KB)")
