#!/bin/bash
# Saves the OpenAI key to .env without showing it, then checks that it works.
cd "$(dirname "$0")/.." || exit 1
umask 077

while true; do
  printf '\nPaste the OpenAI key, then press Enter (nothing will show while you paste): '
  IFS= read -rs key || exit 1
  echo
  key=$(printf '%s' "$key" | tr -d '[:space:]"'"'")
  if [[ ! $key =~ ^sk-[A-Za-z0-9_-]{20,}$ ]]; then
    echo "That does not look like an OpenAI key (it should start with sk-). Try again, or press Ctrl+C to stop."
    continue
  fi
  body=$(mktemp)
  # The key goes in through stdin so it never appears in the process list.
  code=$(printf 'header = "Authorization: Bearer %s"\n' "$key" |
    curl -sS -m 20 -K - -o "$body" -w '%{http_code}' https://api.openai.com/v1/models)
  if [[ $code == 401 ]]; then
    rm -f "$body"
    echo "OpenAI rejected this key. Copy it again and retry."
    continue
  fi
  { grep -v '^OPENAI_API_KEY=' .env 2>/dev/null; echo "OPENAI_API_KEY=$key"; } > .env.new && mv .env.new .env
  echo "Saved to .env (${#key} characters)."
  if [[ $code == 200 ]]; then
    echo "OpenAI accepted the key. Matching models:"
    grep -oE '"id": *"[^"]*"' "$body" | cut -d'"' -f4 | grep -i luna || echo "  (no model with 'luna' in its name on this account)"
  else
    echo "Could not check it with OpenAI (HTTP $code). It is saved, but not verified."
  fi
  rm -f "$body"
  break
done
