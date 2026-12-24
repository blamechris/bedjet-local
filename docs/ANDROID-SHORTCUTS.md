# One-tap BedJet from the Android home screen (HTTP Shortcuts)

An alternative to the browser page in [`TRY-IT.md`](TRY-IT.md): the free, open-source
**HTTP Shortcuts** app (Play Store) puts one button per command on your home screen, a widget,
or the Quick Settings tile. It calls the same daemon API with your token. Nothing is exposed
to the internet; it only talks to your computer on your Wi-Fi.

## Can Google voice start one specific shortcut? No documented way

I checked the primary documentation (2026-12-24):

- HTTP Shortcuts documents these triggers: deep link
  (`http-shortcuts://<shortcut-id>`), "app launcher" shortcuts, a Quick Settings tile, and
  Tasker. Its pages do not mention Google Assistant, Gemini or voice at all.
  <https://http-shortcuts.rmy.ch/advanced>
- Google's own Assistant documentation promises only "*Hey Google, open AppName*" for any Play
  Store app, which opens the app, not one action in it. Voice control of a specific in-app
  action needs the app to declare App Actions, which HTTP Shortcuts does not document, and
  Google now marks App Actions as deprecated.
  <https://developer.android.com/develop/devices/assistant/overview>
- On Android, Gemini is replacing Assistant. Its help says only: "You can ask the Gemini mobile
  app to open a website, your apps, and settings menus" (prompt: "Open [app name]").
  <https://support.google.com/gemini/answer/15235441>
- A routine "open app" action takes an app, not a shortcut inside it. The one report I found of
  Gemini failing to trigger app shortcuts has no visible answer.
  <https://support.google.com/gemini/thread/399049872/>

So voice can at best say "Hey Google, open HTTP Shortcuts", after which you tap a button. That
is not much better than a home-screen button, so use the home screen. If you want to try voice
anyway: pin a shortcut to the home screen with a distinctive name and ask "open <that name>".
This is **untested and not documented to work**.

The closest working fallback is one tap with no voice: pin each shortcut to the home screen
(long-press the shortcut, Place on home screen), or add the HTTP Shortcuts widget, or enable
"Allow triggering via Quick Settings Tile" on the ones you want.

## Set it up (about 5 minutes)

Do the simulator rehearsal first (step 0 of `TRY-IT.md`): the daemon must be running with
`--host <ip>` and `BEDJET_TOKEN` exported.

1. Play Store: install **HTTP Shortcuts** (by Waboodoo).
2. Open it. Menu (three dots), **Import / Export**, **Import from URL**, paste:
   `https://raw.githubusercontent.com/blamechris/bedjet-local/main/deploy/android/bedjet.shortcuts.json`
   then confirm. Seven shortcuts appear: OFF, Cool, Heat, Temp, Fan, Status, Hand Back.
3. Menu, **Variables**. Open **bedjet_address**, set the value to `<ip>:8787` (your
   computer's address from `TRY-IT.md`). Open **bedjet_token**, paste the token. Save.
   The token lives only in the app; the file has none.
4. Tap **BedJet Status**. A box shows the state, with `"link": "connected"`. Tap **BedJet
   Cool**, then **BedJet Temp** (it asks for degrees F), **BedJet Fan** (asks for percent),
   then **BedJet OFF**. Against `--simulate` you also see the red SIMULATOR banner on the
   browser page change.
5. Home screen: long-press a shortcut, **Place on home screen**. Do this for OFF first.

**Heat asks "are you sure?" before sending.** Turbo and extended heat are not offered.

If the import is refused, say so and I will fix the file; the same seven requests are in
the file as plain URLs and JSON bodies (`POST /api/v1/command/...`), so they can also be made
by hand in the app.

## Real BedJet

Only with Chris present and saying go: stop the simulator, start the real daemon as in
`TRY-IT.md` step 1, keep the same token and address, then tap **Cool** first. **OFF** first
to stop; Ctrl-C does not turn the unit off; unplugging at the wall always works.
