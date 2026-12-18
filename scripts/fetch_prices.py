"""Downloads the Rami Levy online-store price list from the chain's public price
transparency site (url.publishedprices.co.il, user "RamiLevi", no password) and
writes data/prices.json for the app.

Each item is [code, name, price, amount, base] where base is "g", "ml" or "u"
(units) and amount is the package size in that base. Standard library only."""
import gzip, io, zipfile, http.cookiejar, json, os, re, sys, urllib.parse, urllib.request, datetime
import xml.etree.ElementTree as ET

SITE = "https://url.publishedprices.co.il"
STORE = os.environ.get("STORE", "039")  # 039 = מרלוג אינטרנט (the online store)
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "data", "prices.json")

jar = http.cookiejar.CookieJar()
web = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
web.addheaders = [("User-Agent", "Mozilla/5.0 (price-list reader)")]

def get(url, data=None):
    body = urllib.parse.urlencode(data).encode() if data is not None else None
    with web.open(url, body, timeout=120) as r:
        return r.read()

def csrf(html):
    m = re.search(rb'name="csrftoken" content="([^"]+)"', html)
    if not m:
        sys.exit("no csrf token on the price site")
    return m.group(1).decode()

def login():
    tok = csrf(get(SITE + "/login"))
    get(SITE + "/login/user", {"username": "RamiLevi", "password": "", "csrftoken": tok})
    return csrf(get(SITE + "/file"))

def stamp(n):
    return re.sub(r"\D", "", n.split(f"-{STORE}-", 1)[1])

def files(tok):
    """The newest PriceFull file, then the hourly partial Price files published after it, oldest first."""
    raw = get(SITE + "/file/json/dir", {"iDisplayLength": "100000", "sSearch": f"-{STORE}-", "csrftoken": tok, "cd": "/"})
    names = [x["fname"] for x in json.loads(raw)["aaData"] if f"-{STORE}-" in x["fname"]]
    full = sorted((n for n in names if n.lower().startswith("pricefull")), key=stamp)
    if not full:
        sys.exit(f"no PriceFull file for store {STORE}")
    base = full[-1]
    parts = sorted((n for n in names if n.lower().startswith("price") and not n.lower().startswith("pricefull")
                    and stamp(n) > stamp(base)), key=stamp)
    return base, parts

def download(fname):
    raw = get(SITE + "/file/d/" + urllib.parse.quote(fname))
    if raw[:2] == b"\x1f\x8b":
        raw = gzip.decompress(raw)
    elif raw[:2] == b"PK":  # some files named .gz are really zip files
        with zipfile.ZipFile(io.BytesIO(raw)) as z:
            raw = z.read(z.namelist()[0])
    return ET.fromstring(raw)

def read_items(root):
    for it in root.iter("Item"):
        t = lambda k: (it.findtext(k) or "").strip()
        try:
            price, qty = float(t("ItemPrice")), float(t("Quantity") or 0)
        except ValueError:
            continue
        name, code = t("ItemNm") or t("ItemName"), t("ItemCode")
        if not name or price <= 0 or "בדיקה" in name:
            continue
        amount, base = to_base(qty, t("UnitQty"), name)
        if not base or amount <= 0:
            continue
        yield [code, re.sub(r"\s+", " ", name), round(price, 2), round(amount, 3), base]

def to_base(qty, unit, name):
    u = unit.replace("'", '"').replace("״", '"').strip()
    if u == "גרם": return qty, "g"
    if u in ('ק"ג', "קג", "קילו"): return qty * 1000, "g"
    if u in ('מ"ל', "מל"): return qty, "ml"
    if u == "ליטר": return qty * 1000, "ml"
    if u in ('יח"', "יח", "יחידה", "1"):
        m = re.search(r"(\d+)\s*(?:יח|יחידות)", name)  # "ביצים 12 יח" is sold as one unit of 12
        if m and qty <= 1:
            return float(m.group(1)), "u"
        return qty or 1, "u"
    return None, None

def main():
    tok = login()
    base, parts = files(tok)
    items = {}
    for x in read_items(download(base)):
        items.setdefault(x[0], x)
    full = len(items)
    applied = 0
    for fname in parts:  # newer prices from the day's hourly updates replace the morning list
        try:
            for x in read_items(download(fname)):
                items[x[0]] = x
            applied += 1
        except Exception as e:
            print(f"skipped {fname}: {e}")
    items = list(items.values())
    if full < 1000:
        sys.exit(f"only {full} items, something is wrong; keeping the old list")
    fname = base + (f" + {applied} updates" if applied else "")
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    with open(OUT, "w", encoding="utf-8") as f:
        json.dump({"updated": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%MZ"),
                   "source": fname, "store": STORE, "items": items}, f, ensure_ascii=False, separators=(",", ":"))
    print(f"{len(items)} items from {fname}")

main()
