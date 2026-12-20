# Builds the app from src.html:
#   index.html                          web version (prices fetched from data/prices.json)
#   android/app/src/main/assets/index.html   Android version (prices bundled + refreshed from PRICE_URL)
import base64, json, os, sys
here = os.path.dirname(os.path.abspath(__file__))
rd = lambda n: open(os.path.join(here, n), encoding="utf-8").read()
safe = lambda s: s.replace("</script", "<\\/script")
src = rd("src.html")
# where bug reports go: set as the BUG_EMAIL variable in the repository's Actions settings
src = src.replace("/*BUG_TO*/", json.dumps(os.environ.get("BUG_EMAIL", "")), 1)
for k, n in (("FONT_HE", "heebo-hebrew-wght-normal.woff2"), ("FONT_LA", "heebo-latin-wght-normal.woff2")):
    src = src.replace("/*%s*/" % k, base64.b64encode(open(os.path.join(here, "fonts", n), "rb").read()).decode(), 1)
src = src.replace("/*PDFJS*/", safe(rd("pdfjs.min.js")), 1).replace("/*PDFJSW*/", safe(rd("pdfjs.worker.min.js")), 1)
pwa = '<link rel="manifest" href="manifest.webmanifest">\n<link rel="icon" href="icon-192.png">\n<link rel="apple-touch-icon" href="icon-192.png">'
web = src.replace("<!--PWA-->", pwa, 1).replace("/*PRICE_URL*/", json.dumps("data/prices.json"), 1).replace("/*PRICES*/", "null", 1)
open(os.path.join(here, "index.html"), "w", encoding="utf-8").write(web)
assets = os.path.join(here, "android/app/src/main/assets")
os.makedirs(assets, exist_ok=True)
if True:
    url = os.environ.get("PRICE_URL", "")
    prices = rd("data/prices.json") if os.path.exists(os.path.join(here, "data/prices.json")) else "null"
    app = src.replace("<!--PWA-->", "", 1).replace("/*PRICE_URL*/", json.dumps(url), 1).replace("/*PRICES*/", safe(prices), 1)
    open(os.path.join(assets, "index.html"), "w", encoding="utf-8").write(app)
print("built", len(web) // 1024, "KB")
# offline text recognition (Hebrew), copied next to the Android page
import shutil
shutil.rmtree(os.path.join(assets, "ocr"), ignore_errors=True)  # on-device text recognition was dropped: photos go to the AI app
