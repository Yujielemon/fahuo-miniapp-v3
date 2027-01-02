"""Static UI contract check (V57 tech-blue palette); not a WeChat compiler."""
import json
import re
from pathlib import Path

root = Path("miniprogram")
config = json.loads((root / "app.json").read_text(encoding="utf-8"))
palette = {"#0F172A", "#16A34A", "#1D4ED8", "#1E40AF", "#2563EB", "#475569", "#5B6B82", "#BFDBFE", "#D97706", "#DBEAFE", "#DC2626", "#E2E8F0", "#EFF6FF", "#F1F5F9", "#FEF2F2", "#FFFFFF", "#DCFCE7", "#FFFBEB"}
assert config["window"]["backgroundColor"].upper() == "#F1F5F9"
assert '@import "styles/foundation.wxss";' in (root / "app.wxss").read_text(encoding="utf-8")
assert (root / "styles/foundation.wxss").is_file()
for page in config["pages"]:
    for ext in (".js", ".json", ".wxml", ".wxss"):
        assert (root / (page + ext)).is_file(), f"Missing {page}{ext}"
    css = (root / (page + ".wxss")).read_text(encoding="utf-8")
    if "position: fixed" in css:
        assert "padding-bottom: calc(" in css and "env(safe-area-inset-bottom)" in css, page
    # Pages mounting the fixed bottom-nav must reserve safe-area space
    # even when they have no fixed element of their own (V7-029).
    wxml = (root / (page + ".wxml")).read_text(encoding="utf-8")
    if "<bottom-nav" in wxml:
        assert "env(safe-area-inset-bottom)" in css, f"{page}: bottom-nav page lacks safe-area padding"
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
    ("#DC2626", "#FFFFFF"), ("#5B6B82", "#FFFFFF"),
    ("#5B6B82", "#F1F5F9"),
]:
    high, low = sorted((luminance(foreground), luminance(background)), reverse=True)
    assert (high + 0.05) / (low + 0.05) >= 4.5, (foreground, background)
# Minimum readable size (V7-030): below 24rpx only count badges may go.
for path in root.rglob("*.wxss"):
    for size in re.findall(r"font-size:\s*(\d+)rpx", path.read_text(encoding="utf-8")):
        assert int(size) >= 22, f"{path}: font-size {size}rpx too small"
# Auxiliary text must not regress to the low-contrast tone.
for path in root.rglob("*.wxss"):
    assert "#94A3B8" not in path.read_text(encoding="utf-8").upper(), f"{path}: #94A3B8 contrast 2.56:1"

# V7-043/044 night-C contracts.
# Dark mode stays explicitly off: the palette is light-only and a full
# dark acceptance has not happened; flipping this needs that review.
assert config.get("darkmode") is False, "darkmode must stay explicitly false"
# No Unicode symbol icons: glyphs may be missing from Android fonts.
for path in list(root.rglob("*.wxml")) + list(root.rglob("*.js")):
    text = path.read_text(encoding="utf-8")
    for glyph in ("\u2302", "\u25b1", "\u25a4", "\u25ce", "\u2315"):
        assert glyph not in text, f"{path}: Unicode icon glyph {glyph!r}"
# Every page reserves safe-area space at the bottom (fixed bar or not),
# and fixed bars cap at the same 900px column as .page on large screens.
for page in config["pages"]:
    css = (root / (page + ".wxss")).read_text(encoding="utf-8")
    assert "env(safe-area-inset-bottom)" in css, f"{page}: no safe-area bottom padding"
    page_json = json.loads((root / (page + ".json")).read_text(encoding="utf-8"))
    if page_json.get("enablePullDownRefresh"):
        js = (root / (page + ".js")).read_text(encoding="utf-8")
        assert "onPullDownRefresh" in js, f"{page}: pull refresh enabled without handler"
for path in root.rglob("*.wxss"):
    css = path.read_text(encoding="utf-8")
    for block in re.findall(r"\{([^{}]*)\}", css):
        if "position: fixed" in block and "bottom" in block and "inset: 0" not in block and "top: 0" not in block:
            assert "max-width: 900px" in block or "max-width:900px" in block, \
                f"{path}: fixed bottom bar not capped to content column: {block[:80]}"
print("Mini Program UI static contracts OK")
