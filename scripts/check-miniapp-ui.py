"""Static UI contract check (V57 tech-blue palette); not a WeChat compiler."""
import json
import re
from pathlib import Path

root = Path("miniprogram")
config = json.loads((root / "app.json").read_text(encoding="utf-8"))
palette = {"#0F172A", "#16A34A", "#1D4ED8", "#1E40AF", "#2563EB", "#475569", "#94A3B8", "#BFDBFE", "#D97706", "#DBEAFE", "#DC2626", "#E2E8F0", "#EFF6FF", "#F1F5F9", "#FEF2F2", "#FFFFFF", "#DCFCE7", "#FFFBEB"}
assert config["window"]["backgroundColor"].upper() == "#F1F5F9"
assert '@import "styles/foundation.wxss";' in (root / "app.wxss").read_text(encoding="utf-8")
assert (root / "styles/foundation.wxss").is_file()
for page in config["pages"]:
    for ext in (".js", ".json", ".wxml", ".wxss"):
        assert (root / (page + ext)).is_file(), f"Missing {page}{ext}"
    css = (root / (page + ".wxss")).read_text(encoding="utf-8")
    if "position: fixed" in css:
        assert "padding-bottom: calc(" in css and "env(safe-area-inset-bottom)" in css, page
for path in root.rglob("*.wxss"):
    colors = {c.upper() for c in re.findall(r"#[0-9a-fA-F]{6}\b|#[0-9a-fA-F]{3}\b", path.read_text(encoding="utf-8"))}
    assert colors <= palette, f"{path}: unexpected palette colors {colors - palette}"

def luminance(hex_color):
    rgb = [int(hex_color[i:i + 2], 16) / 255 for i in (1, 3, 5)]
    linear = [v / 12.92 if v <= 0.04045 else ((v + 0.055) / 1.055) ** 2.4 for v in rgb]
    return sum(c * w for c, w in zip(linear, (0.2126, 0.7152, 0.0722)))

for foreground, background in [
    ("#0F172A", "#FFFFFF"), ("#475569", "#FFFFFF"),
    ("#475569", "#F1F5F9"), ("#475569", "#EFF6FF"),
    ("#FFFFFF", "#2563EB"),
    ("#1E40AF", "#EFF6FF"),
    ("#DC2626", "#FFFFFF"),
]:
    high, low = sorted((luminance(foreground), luminance(background)), reverse=True)
    assert (high + 0.05) / (low + 0.05) >= 4.5, (foreground, background)
print("Mini Program UI static contracts OK")
