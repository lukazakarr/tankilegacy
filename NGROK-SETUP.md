# Retro Tanks — Public play with ngrok

## What friends do
Install `dist\RetroTanks-Setup.exe` → run **Retro Tanks** → join.

## What you (host) do each session

1. Start MySQL + game server (`Flash-Tanki-main`)
2. `setup-ngrok.bat` (once — paste authtoken)
3. `start-ngrok.bat` (keep open)
4. `finish-ngrok-setup.bat` (updates friend Setup when tunnels change)
5. Send friends the new `dist\RetroTanks-Setup.exe` **only when ngrok URL/port changed**, or first time
6. You play from `Client\RetroTanks.exe` (localhost), not the Setup

## Hot-update (no reinstall for friends)

After you change Client SWFs or server data:

1. Run `sync-client-assets.bat` (copies SWFs → server `/assets`)
2. Restart game server if Kotlin/data changed
3. Friends already on the remote Setup reload / rejoin — **no new Setup**

Friends only need a new Setup when ngrok public URL/port changes (flashvars baked into AIR xml).

## Ports
| Service   | Local | Tunnel   |
|-----------|-------|----------|
| Game TCP  | 2351  | ngrok tcp |
| Resources | 8080  | ngrok http |

## Notes
- Free ngrok HTTP URL / TCP port can change when you restart ngrok → re-run `finish-ngrok-setup.bat` and resend Setup.
- `Client\config.xml` always stays `127.0.0.1` for the host.
- playit.gg was removed from this project.
