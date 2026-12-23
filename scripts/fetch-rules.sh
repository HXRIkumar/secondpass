#!/usr/bin/env bash
# Download the official e-invoicing rule packs into vendor/, check each archive
# against a pinned sha256, and unpack it. Then make the plain-text release notes
# the version comparison reads. Safe to re-run: anything already on disk and
# verified is skipped. Nothing inside an archive is ever executed.
#
# Usage: scripts/fetch-rules.sh            (VENDOR_DIR overrides the target dir)
#
# Sources and licences for every pack are in notes/research/rule-packs.md.
# vendor/ is git-ignored: rule files must never be committed.

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
VENDOR_DIR="${VENDOR_DIR:-$ROOT/vendor}"

# pack|version|file|unpack-dir|sha256|url|only
# unpack-dir "-" means the file is kept as downloaded (not an archive).
# "only" (optional) unpacks just that folder of the archive.
# Unversioned URLs (marked below) change in place when a new release ships;
# a hash mismatch on them means "new upstream release", not a broken download.
MANIFEST='
peppol-bis3|3.0.22|peppol-bis-invoice-3-3.0.22.zip|src|c95e22fdf511fd908617568326f7b024f435f08510d953ee4ede4f1aef5be216|https://github.com/OpenPEPPOL/peppol-bis-invoice-3/archive/refs/tags/3.0.22.zip
peppol-bis3|3.0.22|BIS-Billing3-Examples.zip|examples|b3620fea0c7bafdd74b0f82d5afec8deeba119955f98ceade4ddb1147ae5e430|https://docs.peppol.eu/poacc/billing/3.0/files/BIS-Billing3-Examples.zip
peppol-bis3|3.1.0|peppol-bis-invoice-3-3.1.0.zip|src|388d42c936c3d03361670410d76ce4b15790c8c69859f28de7b2250733724835|https://github.com/OpenPEPPOL/peppol-bis-invoice-3/archive/refs/tags/3.1.0.zip
peppol-bis3|3.1.0|BIS-Billing3-Examples.zip|examples|3c941767d185bd7293ccc11af5907812f2f2856b2bf0578613a5fc12c4e3854a|https://docs.peppol.eu/poacc/billing/3.0/2026-Q4/files/BIS-Billing3-Examples.zip
en16931|1.3.16|en16931-ubl-1.3.16.zip|ubl|bafada015efbc5248bf5e05ad2191e1d9833ef96e9dd5f4bce420a747342da85|https://github.com/ConnectingEurope/eInvoicing-EN16931/releases/download/validation-1.3.16/en16931-ubl-1.3.16.zip
en16931|1.3.16|en16931-cii-1.3.16.zip|cii|1cd53cb8a84d38aedc82c0caede217da983a7934dd663f793a092fd66443c561|https://github.com/ConnectingEurope/eInvoicing-EN16931/releases/download/validation-1.3.16/en16931-cii-1.3.16.zip
en16931|1.3.16|eInvoicing-EN16931-validation-1.3.16.zip|src|161c136b7edbeeaa1f1397ee67da017c85062fb52b315ea63a681606a8bb666b|https://github.com/ConnectingEurope/eInvoicing-EN16931/archive/refs/tags/validation-1.3.16.zip
en16931|1.3.17|en16931-ubl-1.3.17.zip|ubl|bf02a0e3f6cbe692a4a28e70be7bdcaded5612b4169b543e13d6cb4f33c29e92|https://github.com/ConnectingEurope/eInvoicing-EN16931/releases/download/validation-1.3.17/en16931-ubl-1.3.17.zip
en16931|1.3.17|en16931-cii-1.3.17.zip|cii|e5f3235824b6b38454b1d54cf3f14e01efb5b33971fbefc4e64997d0ef619e89|https://github.com/ConnectingEurope/eInvoicing-EN16931/releases/download/validation-1.3.17/en16931-cii-1.3.17.zip
en16931|1.3.17|eInvoicing-EN16931-validation-1.3.17.zip|src|a646592f5ca31faa437f47c75b6dce585005d7ad191075a43a065d24acb89546|https://github.com/ConnectingEurope/eInvoicing-EN16931/archive/refs/tags/validation-1.3.17.zip
pint-my|1.3.1|resources.zip|unpacked|bcfa311ffcb082f535c911d12a6b8537115b55e630c71fa1ccf47272271dd3d8|https://docs.peppol.eu/poac/my/pint-my/resources.zip
pint-my-sb|1.3.1|resources.zip|unpacked|a071cddd2c3ab3e9f9a81fa430b06d52c0ef35625d092cd19059939e8730d80f|https://docs.peppol.eu/poac/my/pint-my-sb/resources.zip
pint-ae|1.0.4|resources.zip|unpacked|1e8b0bd595c672ac9d6fc886ddd0eb8027cb39a1d26bebdcb1ada37b7eee491f|https://docs.peppol.eu/poac/ae/pint-ae/resources.zip
pint-ae|1.0.5|resources.zip|unpacked|93197ec3f64e644a71ca0753e830a99f859054797d149556970e1e1c1741fbb9|https://docs.peppol.eu/poac/ae/v1.0.5/pint-ae/resources.zip
peppol-bis3|3.0.22|release-notes.html|-|ab0c26f78c9f04862e2be77d168948d289b06edf56ce44b08cb2ec78843ee9b6|https://docs.peppol.eu/poacc/billing/3.0/release-notes/
peppol-bis3|3.1.0|release-notes.html|-|d2abf0e8ddcb3fca5df92896eb61b1369364b9d1476ced80b85679df02c28ef1|https://docs.peppol.eu/poacc/billing/3.0/2026-Q4/release-notes/
ubl-2.1||UBL-2.1.zip|unpacked|60b80d76394a8a2add90723ecb8e0e2e9d826775de9749df37a72d60703f86ed|https://docs.oasis-open.org/ubl/os-UBL-2.1/UBL-2.1.zip|xsd/
lib||schxslt2-1.11.4.zip|schxslt2|86037e6ed49460d8b84f8ee877ff53f913362ce4c95d3c3ad7869b8e05d2090e|https://codeberg.org/SchXslt/schxslt2/releases/download/v1.11.4/schxslt2-1.11.4.zip
'
# Unversioned: peppol-bis3 3.0.22 examples and release notes, pint-my, pint-my-sb, pint-ae 1.0.4.
# SchXslt2 (MIT licence) compiles the Peppol BIS Schematron, which ships without XSLT. The
# compile itself happens on first use and is cached in vendor/compiled/.

sha256_of() {
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  elif command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    echo "error: need shasum or sha256sum" >&2
    exit 2
  fi
}

# Number of regular files listed in a zip (directory entries end in /),
# optionally only those under one folder.
zip_file_count() {
  unzip -Z1 "$1" | grep -v '/$' | grep -c "^${2:-}" || true
}

# Refuse archives with absolute paths, .. components or symlinks (zip-slip).
zip_is_safe() {
  if unzip -Z1 "$1" | grep -Eq '^/|(^|/)\.\.(/|$)'; then
    echo "  unsafe path inside $1" >&2
    return 1
  fi
  if unzip -Z "$1" | grep -q '^l'; then
    echo "  symlink inside $1" >&2
    return 1
  fi
}

unpack() {
  local zip="$1" dest="$2" only="${3:-}" tmp
  zip_is_safe "$zip" || return 1
  tmp="$(mktemp -d "$(dirname "$dest")/.unpack.XXXXXX")"
  if ! unzip -q -o "$zip" ${only:+"$only*"} -d "$tmp"; then
    rm -rf "$tmp"
    echo "  unzip failed for $zip" >&2
    return 1
  fi
  mv "$tmp" "$dest"
}

process() {
  local pack="$1" version="$2" file="$3" sub="$4" want="$5" url="$6" only="${7:-}"
  local dir="$VENDOR_DIR/$pack${version:+/$version}"
  local zip="$dir/$file" dest="$dir/$sub" got tmp expected actual

  echo "== $pack $version $file"
  mkdir -p "$dir"

  if [ -f "$zip" ]; then
    got="$(sha256_of "$zip")"
    if [ "$got" != "$want" ]; then
      echo "  FAIL: $zip is on disk but its sha256 is $got, expected $want." >&2
      echo "  Not overwriting it. Move it aside and re-run if you want a fresh copy." >&2
      return 1
    fi
    echo "  archive present, sha256 ok"
  else
    tmp="$(mktemp "$dir/.download.XXXXXX")"
    if ! curl -fsSL --proto '=https' --retry 2 --max-time 300 -o "$tmp" "$url"; then
      rm -f "$tmp"
      echo "  FAIL: download failed: $url" >&2
      return 1
    fi
    got="$(sha256_of "$tmp")"
    if [ "$got" != "$want" ]; then
      rm -f "$tmp"
      echo "  FAIL: sha256 mismatch for $url" >&2
      echo "    expected $want" >&2
      echo "    got      $got" >&2
      echo "  If this URL is unversioned, upstream has probably published a new release." >&2
      return 1
    fi
    mv "$tmp" "$zip"
    echo "  downloaded, sha256 ok"
  fi

  [ "$sub" = "-" ] && return 0
  expected="$(zip_file_count "$zip" "$only")"
  if [ -d "$dest" ] && [ -n "$(ls -A "$dest")" ]; then
    actual="$(find "$dest" -type f | wc -l | tr -d ' ')"
    if [ "$actual" = "$expected" ]; then
      echo "  already unpacked in $dest ($actual files)"
      return 0
    fi
    echo "  FAIL: $dest has $actual files but the archive lists $expected. Not touching it." >&2
    return 1
  fi
  [ -d "$dest" ] && rmdir "$dest"
  unpack "$zip" "$dest" "$only" || return 1
  echo "  unpacked into $dest ($expected files)"
}

command -v curl >/dev/null 2>&1 || { echo "error: curl not found" >&2; exit 2; }
command -v unzip >/dev/null 2>&1 || { echo "error: unzip not found" >&2; exit 2; }
mkdir -p "$VENDOR_DIR"

ok=0
failed=0
failures=''
while IFS='|' read -r pack version file sub sha url only; do
  [ -z "$pack" ] && continue
  if process "$pack" "$version" "$file" "$sub" "$sha" "$url" "$only"; then
    ok=$((ok + 1))
  else
    failed=$((failed + 1))
    failures="$failures  $pack $version $file"$'\n'
  fi
done <<EOF
$MANIFEST
EOF

# Plain-text release notes, read by the version comparison to check rule ids.
# Made once; delete a .txt to make it again.
text_from() {
  local kind="$1" src="$2" out="$3"
  echo "== text $out"
  if [ -f "$out" ]; then echo "  present"; return 0; fi
  if [ ! -f "$src" ]; then echo "  FAIL: $src is missing" >&2; return 1; fi
  case "$kind" in
    pdf)
      if ! command -v pdftotext >/dev/null 2>&1; then
        echo "  SKIP: pdftotext not found. Install poppler (macOS: brew install poppler;" >&2
        echo "  Debian/Ubuntu: sudo apt install poppler-utils) and re-run." >&2
        return 0
      fi
      pdftotext "$src" "$out.tmp" ;;
    html)
      if ! command -v python3 >/dev/null 2>&1; then
        echo "  SKIP: python3 not found. Install Python 3 and re-run." >&2
        return 0
      fi
      python3 -I "$ROOT/scripts/html-to-text.py" "$src" "$out.tmp" ;;
  esac || { rm -f "$out.tmp"; echo "  FAIL: could not convert $src" >&2; return 1; }
  mv "$out.tmp" "$out"
  echo "  made from $src"
}

TEXTS='
pdf|pint-ae/1.0.4/unpacked/common/docs/specialized-release-notes.pdf|pint-ae/1.0.4/release-notes.txt
pdf|pint-ae/1.0.5/unpacked/common/docs/specialized-release-notes.pdf|pint-ae/1.0.5/release-notes.txt
html|peppol-bis3/3.0.22/release-notes.html|peppol-bis3/3.0.22/release-notes.txt
html|peppol-bis3/3.1.0/release-notes.html|peppol-bis3/3.1.0/release-notes.txt
'
while IFS='|' read -r kind src out; do
  [ -z "$kind" ] && continue
  if text_from "$kind" "$VENDOR_DIR/$src" "$VENDOR_DIR/$out"; then
    ok=$((ok + 1))
  else
    failed=$((failed + 1))
    failures="$failures  text $out"$'\n'
  fi
done <<EOF
$TEXTS
EOF

echo
echo "$ok ok, $failed failed (target: $VENDOR_DIR)"
if [ "$failed" -gt 0 ]; then
  printf 'Failed:\n%s' "$failures" >&2
  exit 1
fi
