"""Static UI contract check; not a WeChat compiler."""
import json
import re
from pathlib import Path

root = Path("miniprogram")
config = json.loads((root / "app.json").read_text(encoding="utf-8"))
palette = {"#17634E", "#124638", "#EAF4EF", "#202B28", "#45544E", "#5F6E67", "#DCE5DF", "#F5F7F5", "#FFFFFF", "#EFF3F0", "#B83E2D", "#20734E", "#92510D", "#A63830", "#FFF1EE", "#E0F0E9", "#087C48", "#F0F7F3", "#B9D8C8", "#4C6258", "#174F3D"}
assert config["window"]["backgroundColor"].upper() == "#F5F7F5"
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
    ("#202B28", "#FFFFFF"), ("#5F6E67", "#FFFFFF"),
    ("#5F6E67", "#F5F7F5"), ("#5F6E67", "#EAF4EF"),
    ("#FFFFFF", "#17634E"), ("#FFFFFF", "#087C48"),
    ("#174F3D", "#F0F7F3"), ("#4C6258", "#F0F7F3"),
    ("#B83E2D", "#FFFFFF"), ("#A63830", "#FFF1EE"),
]:
    high, low = sorted((luminance(foreground), luminance(background)), reverse=True)
    assert (high + 0.05) / (low + 0.05) >= 4.5, (foreground, background)
print("Mini Program UI static contracts OK")
