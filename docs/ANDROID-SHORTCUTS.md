# One-tap BedJet from the Android home screen (HTTP Shortcuts)

An alternative to the browser page in [`TRY-IT.md`](TRY-IT.md): the free, open-source
**HTTP Shortcuts** app (Play Store) puts one button per command on your home screen, a widget
or the Quick Settings tile. Each button calls the same daemon API with your token.

**Keep it on your home Wi-Fi.** The connection is plain http with a bearer token, so use it
only on a network you trust (not guest or public Wi-Fi). Do not port-forward it or put it
behind a tunnel. Never paste the token into a URL, a chat or a screenshot. If the phone is
lost, restart the daemon with a new `BEDJET_TOKEN`.

## Set it up (about 5 minutes)

Do the simulator rehearsal first (step 0 of `TRY-IT.md`): the daemon must be running with
`--host <ip>` and `BEDJET_TOKEN` exported.

1. Play Store: install **HTTP Shortcuts** (by Waboodoo).
2. Open it. Menu (three dots), **Import / Export**, **Import from URL**, paste:
   `https://raw.githubusercontent.com/blamechris/bedjet-local/main/deploy/android/bedjet.shortcuts.json`
   and confirm. (Or download that file and use **Import from File**.) Seven shortcuts
   appear: OFF, Cool, Heat, Temp, Fan, Status, Hand Back.
   Check afterwards: every shortcut's URL must start with `http://{{bedjet_address}}/`. If
   one points anywhere else, delete the import.
3. Menu, **Global Variables**. Open **bedjet_address** and set it to `<ip>:8787`: the digits
   only, as in `TRY-IT.md`, with no `http://` and no trailing slash, and an IP, not a name.
   Open **bedjet_token** and paste the token. Save. The token lives only in the app; the
   shared file has none.
4. Tap **BedJet Status**. A box shows the state, including `"link": "connected"`. Then **BedJet
   Cool**, **BedJet Temp** (asks for degrees F), **BedJet Fan** (asks for percent) and
   **BedJet OFF**. Against `--simulate` you can watch the browser page change.
   - `unauthorized` or 401: the token is empty or wrong.
   - A connection error: wrong address, or the daemon was not started with `--host <ip>`.
5. Home screen: long-press a shortcut, **Place on home screen**. Do **OFF** first.

**Heat asks "are you sure?" before sending.** Turbo and extended heat are not offered, and
the daemon refuses them anyway.

If the import is refused, open an issue. The seven requests are plain (`POST
/api/v1/command/...` with a JSON body and an `Authorization: Bearer` header), so they can also
be made by hand in the app.

## Real BedJet

Only when you are in the room and ready: stop the simulator, start the real daemon as in
`TRY-IT.md` step 1 with the same token and address, then tap **Cool** first. Press **OFF**
to stop. Ctrl-C does not turn the unit off; unplugging at the wall always works.

## Voice: no documented way to start one specific shortcut

Checked in December 2026 against primary documentation:

- HTTP Shortcuts documents these triggers: a deep link (`http-shortcuts://<shortcut-id>`),
  "app launcher" shortcuts, a Quick Settings tile, and Tasker. Its page does not mention
  Google Assistant, Gemini or voice. <https://http-shortcuts.rmy.ch/advanced>
- Google's Assistant developer page promises "Hey Google, open AppName" for a Play Store app.
  That opens the app, not one action inside it. Voice control of a specific in-app action
  needs the app to declare App Actions, and HTTP Shortcuts does not document doing so.
  <https://developer.android.com/develop/devices/assistant/overview>
- Gemini's help lists "You can ask the Gemini mobile app to open a website, your apps, and
  settings menus", with the prompt "Open [app name]". <https://support.google.com/gemini/answer/15235441>
- A user report titled "Gemini cannot trigger Shortcut actions for our Android app" has no
  visible answer. <https://support.google.com/gemini/thread/399049872/>

So voice can at best open the app ("open HTTP Shortcuts") and you then tap a button. The
closest working fallback is one tap with no voice: shortcuts pinned to the home screen, the
HTTP Shortcuts widget, or the Quick Settings tile ("Allow triggering via Quick Settings
Tile" on the shortcut). Pinning a shortcut with a distinctive name and saying "open <name>"
is worth a minute to try, but it is untested and not documented to work.
