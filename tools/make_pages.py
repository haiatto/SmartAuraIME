"""Aura に入っているページから、https の置き場に置く Bluetooth 専用版 (pages/index.html) を作る。"""
import pathlib
root = pathlib.Path(__file__).resolve().parent.parent
html = (root / "app/src/main/assets/index.html").read_text(encoding="utf-8")
mark = '<meta charset="utf-8">'
assert html.count(mark) == 1
out = root / "pages"
out.mkdir(exist_ok=True)
(out / "index.html").write_text(html.replace(mark, mark + '\n<meta name="ble-only" content="1">\n<meta name="robots" content="noindex">'), encoding="utf-8")
print("ok", out / "index.html")
