"""Check tracked sources for whitespace and merge markers on Linux and Windows."""
from pathlib import Path
import subprocess

EXTENSIONS = {".java", ".yaml", ".yml", ".xml", ".properties", ".py"}
names = subprocess.check_output(["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard"]).decode().split("\0")
errors = []
for name in names:
    file = Path(name)
    if file.suffix not in EXTENSIONS or not file.is_file():
        continue
    raw = file.read_text(encoding="utf-8-sig")
    if raw and not raw.endswith("\n"):
        errors.append(f"{name}: missing final newline")
    for number, line in enumerate(raw.splitlines(), 1):
        if line.rstrip() != line or line.startswith(("<<<<<<< ", ">>>>>>> ")):
            errors.append(f"{name}:{number}: whitespace or merge marker")
if errors:
    raise SystemExit("\n".join(errors))
