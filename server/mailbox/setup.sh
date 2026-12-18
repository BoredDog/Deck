#!/usr/bin/env bash
# Installs or updates the Deck mailbox on this server. Safe to run again:
# it keeps your token, stored messages and backups, and only replaces the container named deck-mailbox.
set -euo pipefail
cd "$(dirname "$0")"

NAME=deck-mailbox
IMAGE=deck-mailbox:latest
PORT=7420
BASE="$HOME/Containers/deck-mailbox"
DATA="$BASE/data"
TOKEN_FILE="$BASE/token"
BACKUP="$HOME/Backups/Deck"

say() { printf '\n==> %s\n' "$*"; }
die() { printf '\nERROR: %s\n' "$*" >&2; exit 1; }

[ "$(id -u)" -ne 0 ] || die "Run this as your normal user, not with sudo. It asks for sudo itself when needed."
for cmd in docker python3 curl tailscale; do
  command -v "$cmd" >/dev/null || die "'$cmd' is not installed."
done
[ -f server.py ] && [ -f Dockerfile ] || die "Run this from the folder that has server.py and Dockerfile."

DOCKER=(docker)
if ! docker info >/dev/null 2>&1; then
  sudo docker info >/dev/null 2>&1 || die "Docker isn't answering. Is it running? (sudo systemctl status docker)"
  DOCKER=(sudo docker)
fi

say "Data folder and token in $BASE"
mkdir -p "$DATA"
chmod 700 "$BASE" "$DATA"
if [ ! -e "$TOKEN_FILE" ]; then
  # noclobber (set -C): never overwrite a token that appeared meanwhile
  ( umask 077; set -C
    python3 -c 'import base64; print(base64.urlsafe_b64encode(open("/dev/urandom","rb").read(32)).rstrip(b"=").decode())' > "$TOKEN_FILE" )
  echo "Made a new server token."
else
  echo "Keeping the existing token."
fi
TOKEN=$(tr -d '[:space:]' < "$TOKEN_FILE")
[ "${#TOKEN}" -ge 16 ] || die "$TOKEN_FILE looks empty or broken. Look at it; delete it only if you mean to make a new token (then re-link the Mac)."

say "Backup folder $BACKUP"
if [ ! -d "$BACKUP" ]; then
  mkdir -p "$BACKUP"
  chmod 755 "$BACKUP"
  echo "Made it."
else
  echo "Keeping the existing folder and everything in it."
fi

say "Building the image"
"${DOCKER[@]}" build -t "$IMAGE" .

say "Starting the container"
if "${DOCKER[@]}" container inspect "$NAME" >/dev/null 2>&1; then
  echo "Replacing the old $NAME container (messages and token are kept)."
  "${DOCKER[@]}" stop "$NAME" >/dev/null
  "${DOCKER[@]}" rm "$NAME" >/dev/null
fi
# Runs as you (uid:gid), so it can read the token (mode 600) and write the data folder.
"${DOCKER[@]}" run -d --name "$NAME" --restart unless-stopped \
  --read-only --tmpfs /tmp \
  -p "127.0.0.1:$PORT:7420" \
  -v "$DATA:/data" \
  -v "$BACKUP:/backup" -e DECK_BACKUP=/backup \
  -v "$TOKEN_FILE:/run/token:ro" -e DECK_TOKEN_FILE=/run/token \
  --user "$(id -u):$(id -g)" \
  --cap-drop ALL --security-opt no-new-privileges \
  --log-opt max-size=5m --log-opt max-file=2 --memory 256m --pids-limit 128 \
  "$IMAGE" >/dev/null

# Token goes to curl on stdin (-K -), so it never shows up in the process list.
health() { printf 'header = "Authorization: Bearer %s"\n' "$TOKEN" | curl -fsS -K - --max-time 10 "$@"; }

out=""
for _ in $(seq 1 30); do
  out=$(health "http://127.0.0.1:$PORT/v1/health" 2>/dev/null || true)
  [ "$out" = ok ] && break
  sleep 1
done
if [ "$out" != ok ]; then
  "${DOCKER[@]}" logs --tail 30 "$NAME" >&2 || true
  die "The mailbox didn't answer on 127.0.0.1:$PORT. Its last log lines are above."
fi
echo "Mailbox is running on 127.0.0.1:$PORT."

HOST=$(tailscale status --json 2>/dev/null | python3 -c 'import json,sys; print(json.load(sys.stdin)["Self"]["DNSName"].rstrip("."))' 2>/dev/null || true)
[ -n "$HOST" ] || die "Couldn't read this machine's Tailscale name from 'tailscale status --json'. Is Tailscale up and logged in (tailscale status), with MagicDNS on? The mailbox itself is running fine; fix that and run ./setup.sh again."

# Funnel opens port 443 to the internet. Stop if anything besides our /deck path is served
# on this machine, so turning Funnel on can't publish it too.
SERVE=$(sudo tailscale serve status --json) || die "Couldn't read Tailscale's serve settings (sudo tailscale serve status --json)."
OTHER=$(printf '%s' "$SERVE" | python3 -c '
import json, sys
c = json.loads(sys.stdin.read() or "{}")
ours = (sys.argv[1] + ":443", "/deck")
bad = [hp + p for hp, w in (c.get("Web") or {}).items() for p in (w.get("Handlers") or {}) if (hp, p) != ours]
bad += ["TCP port " + p for p, t in (c.get("TCP") or {}).items() if (t or {}).get("TCPForward")]
bad += ["service " + s for s in (c.get("Services") or {})]
bad += ["a foreground serve or funnel session"] if c.get("Foreground") else []
print("\n".join("  " + b for b in bad))' "$HOST") || die "Couldn't understand Tailscale's serve settings."
if [ -n "$OTHER" ]; then
  die "Tailscale already serves something else on this machine:
$OTHER
Turning on Funnel for port 443 could publish it to the internet too. Look at 'sudo tailscale serve status',
remove what you don't want public (sudo tailscale serve reset clears all of it), then run ./setup.sh again."
fi

say "Publishing it on the internet with Tailscale Funnel at https://$HOST/deck"
if ! sudo tailscale funnel --bg --set-path /deck "http://127.0.0.1:$PORT"; then
  cat >&2 <<EOF

ERROR: Tailscale Funnel didn't turn on. Tailscale's own message is above.
Usually this means Funnel (or HTTPS certificates) isn't enabled for your tailnet yet.
Open the link Tailscale printed above, or https://login.tailscale.com/admin/dns
(turn on HTTPS) and allow Funnel for this machine, then run ./setup.sh again.
The mailbox itself is running fine; only the internet part is missing.
EOF
  exit 1
fi

say "Checking https://$HOST/deck/v1/health from the internet side"
# DNS over HTTPS skips MagicDNS, so this goes the public way, like the phone on mobile data.
ok=""
for _ in $(seq 1 12); do
  if [ "$(health --doh-url https://1.1.1.1/dns-query "https://$HOST/deck/v1/health" 2>/dev/null || true)" = ok ]; then
    ok=1; break
  fi
  sleep 5
done
if [ -n "$ok" ]; then
  echo "Works from the internet."
else
  echo "Not reachable from the internet yet. The first time, Funnel's public name can take a few"
  echo "minutes to appear. Try the Mac's Test button in a few minutes; if it still fails, run"
  echo "'tailscale funnel status' and check that Funnel is allowed for this machine."
fi

TSIP=$(tailscale ip -4 2>/dev/null | head -n1 || true)
say "Done. Your server link (it works like a password, keep it private):"
echo
echo "  deck-server://$HOST/deck?t=$TOKEN"
echo
echo "Put it in Deck on the Mac: Settings -> Phone -> paste the link."
echo "To copy it straight into the Mac's clipboard instead, run this ON THE MAC:"
echo
echo "  ssh $(whoami)@${TSIP:-$HOST} 'printf \"deck-server://$HOST/deck?t=%s\" \"\$(cat ~/Containers/deck-mailbox/token)\"' | pbcopy"
echo
