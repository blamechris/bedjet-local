# Try it from your phone

Control the BedJet from Chrome on an Android phone. Nothing to install on the phone.

## 0. Rehearse with no BedJet (safe, do this first)

```bash
uv sync --locked --extra http
export BEDJET_TOKEN=$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')
echo "$BEDJET_TOKEN"
uv run bedjet serve --simulate --host 0.0.0.0
```

On the phone, on the same Wi-Fi, open `http://<computer-LAN-address>:8787/`, paste the token,
and press buttons. The simulator opens no Bluetooth and heats nothing.

## 1. With the real BedJet (you present, in the room)

1. Close the BedJet app on your phone (only one Bluetooth client at a time).
2. Have the BedJet in view and know where its plug is. **Unplugging at the wall is the stop.**
3. Computer within about 10 m of the BedJet, on your Wi-Fi:

   ```bash
   export BEDJET_TOKEN=$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')
   echo "$BEDJET_TOKEN"
   uv run bedjet serve <your-bedjet-address> --host 0.0.0.0
   ```

   The address is the one in `devices.local.toml` (`bedjet discover` lists it).
4. Phone: open `http://<computer-LAN-address>:8787/` in Chrome, paste the token, Save.
5. First command: press **Cool** (the gentlest verified mode). The state line should change
   within a few seconds. Then try Temp +/-, Fan +/-.
6. **Heat** asks for a confirmation. Turbo and extended heat are not offered and stay locked.

## Stopping

- **OFF** button on the page.
- **Hand back to the BedJet app** releases Bluetooth for 5 minutes so the vendor app can connect.
- Ctrl-C in the terminal stops the daemon and frees Bluetooth.
- Unplug the BedJet at the wall. This always works.

## Add to Home screen

Chrome menu, then Add to Home screen. Over plain http this is a shortcut that opens in a
browser tab; it becomes a standalone app only over https (see ADR-0007).

## Never

Do not port-forward this or put it on the internet. It is for your home network only.
