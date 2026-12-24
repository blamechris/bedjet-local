# Try it from your phone

Control the BedJet from Chrome on an Android phone. Nothing to install on the phone.

## What you need

- A computer (the Mac) with this repo checked out, `uv` installed, on the same Wi-Fi as your
  phone. Open a terminal in the repo folder.
- Its LAN address: `ipconfig getifaddr en0` (Wi-Fi on a Mac). Call it `<ip>` below.
- macOS may ask to allow incoming connections for Python the first time: allow it.

## 0. Rehearse with no BedJet (safe, do this first)

```bash
uv sync --locked --extra http
export BEDJET_TOKEN=$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')
echo "$BEDJET_TOKEN"
uv run bedjet serve --simulate --host <ip>
```

Send yourself the token (a notes app or a message to yourself) so you can paste it on the
phone. On the phone, open `http://<ip>:8787/` in Chrome, paste the token, Save, and press
buttons. The page shows a red SIMULATOR banner; it opens no Bluetooth and heats nothing.
If the page does not load, check from the phone that `http://<ip>:8787/healthz` answers.

## 1. With the real BedJet (you present, in the room)

1. Close the BedJet app on your phone (only one Bluetooth client at a time).
2. Have the BedJet in view and know where its plug is. **Unplugging at the wall is the stop.**
3. Computer within about 10 m of the BedJet, on your Wi-Fi. Stop the rehearsal (Ctrl-C), then:

   ```bash
   uv run bedjet serve <your-bedjet-address> --host <ip>
   ```

   (same `BEDJET_TOKEN` still exported). The address is in `devices.local.toml`;
   `uv run bedjet discover` lists it.
4. Phone: open `http://<ip>:8787/`, paste the token, Save. No SIMULATOR banner this time.
5. First command: press **Cool**. The state line should change within a few seconds. Then
   try Temp +/- and Fan +/-.
6. **Heat** asks for a confirmation showing the target. Turbo and extended heat are not
   offered and stay locked.

## Stopping

1. Press **OFF** on the page. **Ctrl-C does not turn the BedJet off**: it only releases
   Bluetooth, and the unit keeps running in whatever mode it was in. This unit has no working
   physical remote.
2. **Hand back to the BedJet app** releases Bluetooth for 5 minutes so the vendor app can
   connect (it can then turn the unit off too).
3. Ctrl-C in the terminal stops the daemon.
4. Unplug the BedJet at the wall. This always works.

## One-tap buttons instead of the browser

[`ANDROID-SHORTCUTS.md`](ANDROID-SHORTCUTS.md): an importable HTTP Shortcuts set, plus what
Google documents about voice (short version: no voice trigger for one specific shortcut).

## Add to Home screen

Chrome menu, then Add to Home screen. Over plain http this is a shortcut that opens in a
browser tab; it becomes a standalone app only over https (see ADR-0007).

## Never

Do not port-forward this or put it on the internet. It is for your home network only.
