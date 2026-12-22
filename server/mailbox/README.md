# Deck mailbox

A tiny server that passes messages between Deck on your Mac and Deck on your phone.
It runs in Docker on your home server, and Tailscale Funnel puts it on the internet at
`https://<your server>.ts.net/deck`. The full protocol is in `docs/sync.md`.

**What it stores:** only encrypted blobs. The Mac and phone encrypt every message before they send it, and the server has no key to open it. It sees random-looking bytes, a mailbox id and the queue name (`mac` or `phone`). Messages are deleted 14 days after they arrive at the latest; normally the other side deletes them as soon as it reads them. It never logs message contents, your token or mailbox ids.

**Who can use it:** only someone with the server token (made by `setup.sh`, kept in `~/Containers/deck-mailbox/token`). Without it, every request gets 401.

## Backups

Deck on the phone and the Mac can also back up files here ("Back up to home server", and phone photos if you turn that on). These are **plain files**, not encrypted, so you can open them on the server like any other file. They land in `~/Backups/Deck/<device>/…`, for example `~/Backups/Deck/Nord 4/Photos/2026/12/IMG_20261218_101500.jpg`. A file still uploading ends in `.part`; one untouched for 7 days is deleted (so don't keep your own `.part` files in that folder). The server never shows or sends these files to anyone; uploads only.

```sh
ls -R ~/Backups/Deck | less          # see what's there
du -sh ~/Backups/Deck/*              # space per device
rm -r "$HOME/Backups/Deck/Nord 4/Shared/2026-12-18"   # remove what you don't want (check the path first)
```

Uploads stop with "disk full" when less than 10 GiB would be left free.

## Deck Drop transfers

Big files between your Mac and phone (Deck Drop) pass through here when the two aren't on the same Wi-Fi. Unlike backups, **these are encrypted end to end**: the sending device seals the file before upload, and the server only stores ciphertext under a random id, with no file name. They live in `~/Containers/deck-mailbox/data/transfers` (inside the container: `/data/transfers`). The receiving device deletes each one as soon as it has it; anything left is deleted 24 hours after upload. At most 64 wait at once, each up to 16 GiB, and an upload is refused when less than 10 GiB would be left free.

## Install

From the Mac, copy this folder to the server and run the setup script there:

```sh
scp -r server/mailbox home@100.65.190.74:~/deck-mailbox-src
ssh -t home@100.65.190.74 'cd ~/deck-mailbox-src && ./setup.sh'
```

The script builds the image, starts the `deck-mailbox` container (only on `127.0.0.1:7420`), turns on Funnel for the `/deck` path (it asks for your sudo password; it stops instead if Tailscale already serves anything else on this machine, so Funnel can't publish it), checks it, and prints the **server link** `deck-server://…`. Paste that link into Deck on the Mac: Settings → Phone.

If Funnel isn't enabled for your tailnet yet, the script stops and shows Tailscale's message with the link to enable it. Enable it, then run `./setup.sh` again.

## Update

Copy the new folder over the old one and run `./setup.sh` again. It keeps your token, stored messages and backups and only replaces the `deck-mailbox` container.

## Logs and status

```sh
docker logs -f deck-mailbox        # one line per request: method, path (box ids, transfer ids and backup names hidden), status
docker ps --filter name=deck-mailbox
tailscale funnel status
```

## Uninstall

```sh
sudo tailscale funnel --https=443 --set-path=/deck off   # stop publishing /deck
docker stop deck-mailbox && docker rm deck-mailbox
docker rmi deck-mailbox:latest
```

If you have nothing else on Funnel or Serve, `sudo tailscale funnel reset` also clears it all (it removes every Funnel/Serve setting on this machine, so check `tailscale funnel status` first).

The token and any leftover messages stay in `~/Containers/deck-mailbox`, and your backups stay in `~/Backups/Deck`. Delete that folder yourself only if you're sure; a new install then makes a new token and you paste a new server link on the Mac.

## Tests

```sh
python3 -m unittest -v test_server.py
```
