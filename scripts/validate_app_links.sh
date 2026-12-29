#!/usr/bin/env bash
# Read-only validation of the app-link verification files and the link landing pages (brief §12.3).
#   scripts/validate_app_links.sh https://staging.nibras.example
#   scripts/validate_app_links.sh http://localhost:8080          # local backend
# Exit code 0 = all checks passed. Only GET requests are made; nothing is changed anywhere.
set -u
BASE="${1:-http://localhost:8080}"
BASE="${BASE%/}"
fail=0
ok()   { printf '  \033[32mOK\033[0m   %s\n' "$1"; }
bad()  { printf '  \033[31mFAIL\033[0m %s\n' "$1"; fail=1; }
check(){ if [ "$1" = "0" ]; then ok "$2"; else bad "$2"; fi; }

echo "Validating $BASE"

# ── Android: /.well-known/assetlinks.json ──────────────────────────────────
echo "assetlinks.json"
tmp=$(mktemp); trap 'rm -f "$tmp" "$tmp.h"' EXIT
code=$(curl -sS -o "$tmp" -D "$tmp.h" -w '%{http_code}|%{redirect_url}' "$BASE/.well-known/assetlinks.json")
status=${code%%|*}; redir=${code#*|}
[ "$status" = "200" ];                                              check $? "HTTP 200 (got $status)"
[ -z "$redir" ];                                                    check $? "no redirect"
grep -qi '^content-type:.*application/json' "$tmp.h";               check $? "content-type application/json"
python3 - "$tmp" <<'PY'
import json,sys,re
d=json.load(open(sys.argv[1]))
t=d[0]["target"]
assert d[0]["relation"]==["delegate_permission/common.handle_all_urls"]
assert t["namespace"]=="android_app" and t["package_name"]
fps=t["sha256_cert_fingerprints"]
assert fps and all(re.fullmatch(r"([0-9A-F]{2}:){31}[0-9A-F]{2}",f) for f in fps)
print("PLACEHOLDER" if all(set(f.replace(":",""))=={"0"} for f in fps) else "REAL")
PY
rc=$?; check $rc "valid JSON: relation, package_name, SHA-256 fingerprint format"
python3 - "$tmp" <<'PY' | grep -q PLACEHOLDER && echo "  NOTE  fingerprint is the all-zero PLACEHOLDER: set nibras.share.android.sha256 to the release certificate before production"
import json,sys
fps=json.load(open(sys.argv[1]))[0]["target"]["sha256_cert_fingerprints"]
print("PLACEHOLDER" if all(set(f.replace(":",""))=={"0"} for f in fps) else "REAL")
PY

# ── iOS: /.well-known/apple-app-site-association ───────────────────────────
echo "apple-app-site-association"
code=$(curl -sS -o "$tmp" -D "$tmp.h" -w '%{http_code}|%{redirect_url}|%{size_download}' "$BASE/.well-known/apple-app-site-association")
status=${code%%|*}; rest=${code#*|}; redir=${rest%%|*}; size=${rest#*|}
[ "$status" = "200" ];                                              check $? "HTTP 200 (got $status)"
[ -z "$redir" ];                                                    check $? "no redirect (iOS refuses redirects)"
grep -qi '^content-type:.*application/json' "$tmp.h";               check $? "content-type application/json"
[ "$size" -lt 131072 ];                                             check $? "under 128 KB ($size bytes)"
python3 - "$tmp" <<'PY'
import json,sys
d=json.load(open(sys.argv[1]))["applinks"]["details"][0]
assert d["appIDs"] and all("." in a for a in d["appIDs"])
paths={c["/"] for c in d["components"]}
assert paths=={"/p/*","/r/*","/u/*"}, paths
PY
check $? "valid JSON: appIDs (TEAMID.bundle) and only /p/* /r/* /u/* paths"

# ── Landing pages ──────────────────────────────────────────────────────────
echo "landing pages"
code=$(curl -sS -o "$tmp" -D "$tmp.h" -w '%{http_code}' "$BASE/p/zzzzzzzzzz")
[ "$code" = "404" ];                                                check $? "unknown token → 404 (got $code)"
grep -qi 'name="robots" content="noindex"' "$tmp";                  check $? "unknown token page is noindex"
! grep -qiE 'og:title|og:image' "$tmp";                             check $? "unknown token leaks no title/image"
code=$(curl -sS -o "$tmp" -D "$tmp.h" -w '%{http_code}' "$BASE/share-preview/brand.png")
[ "$code" = "200" ];                                                check $? "brand preview image 200 (got $code)"
python3 - "$tmp" <<'PY'
import struct,sys
b=open(sys.argv[1],"rb").read()
assert b[:8]==b"\x89PNG\r\n\x1a\n"
w,h=struct.unpack(">II",b[16:24]); assert (w,h)==(1200,630),(w,h)
PY
check $? "preview is a 1200×630 PNG"
echo
if [ "$fail" = "0" ]; then echo "All checks passed."; else echo "Some checks FAILED."; fi
exit $fail
