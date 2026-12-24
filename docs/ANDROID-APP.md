# Get the BedJet Local app onto your phone

A private Android app, installed through Google Play internal testing, then a first attended
run against the real BedJet. The phone cannot sideload an APK, so Play is the way in.

The app is in `android/` (`com.blamechris.bedjetlocal`, "BedJet Local", minSdk 31, version 0.1.0).
The phone must run Android 12 or newer.
No internet permission, no accounts, no analytics. It asks for "Nearby devices" (Bluetooth) only.
See ADR-0008.

"BedJet" is the maker's trademark. That is fine for a private internal test. The listing name
would need rethinking before any wider release.

## Part A. Play Console, one time
Menu names come from Google's help pages (linked). If a label differs on screen, trust the screen.

### A1. Developer account
1. Sign up with the Google account you will also use on the phone. You must be 18 or older.
   [Create a developer account](https://support.google.com/googleplay/android-developer/answer/6112435).
2. Accept the Developer Distribution Agreement and pay the one-time US$25 fee. Prepaid cards are
   not accepted.
3. Choose **Personal**.
4. Do the identity check. Google says it may ask for a government ID and a card in your legal name.
5. Device check. Google says personal accounts must verify an Android device with the Play
   Console mobile app "before publishing"
   ([device verification](https://support.google.com/googleplay/android-developer/answer/14316361)).
   Install the Play Console app on the phone and follow it. The page says it takes under a minute.
   Google's pages do not say whether this must happen before the first upload. Do it first anyway.

### A2. Does the "12 testers for 14 days" rule apply to us?
No, going by Google's wording. The page says personal accounts created after 13 November 2023
"must run a closed test for their app with a minimum of 12 testers" opted in for at least 14
days. It lists the access requirement for internal testing as "None." and says that closed
testing is required "before applying to publish your app to production". So it gates production
only. Internal testing is "optional, but recommended as a starting point".
Source: [App testing requirements for new personal developer accounts](https://support.google.com/googleplay/android-developer/answer/14151465).
We never go to production, so we never meet this rule.

### A3. Create the app
1. Play Console, **Create app**.
   ([Create and set up your app](https://support.google.com/googleplay/android-developer/answer/9859152))
2. Name: `BedJet Local`. Default language. **App** (not Game). **Free**.
3. Package name (permanent, per the page): `com.blamechris.bedjetlocal`. Contact email: yours.
4. Declarations: accept the Developer Program Policies and US export laws boxes, and accept the
   **Play App Signing** terms. Do accept. Play App Signing is what lets Play reset a lost upload key.
5. **Create app**.
6. Dashboard tasks (store listing, content rating, data safety, ads, target audience) can wait
   for internal testing: Google says you can start an internal test before finishing setup
   ([test setup](https://support.google.com/googleplay/android-developer/answer/9845334)).
   If it insists: no ads; data safety = collects and shares no data; not a health app; minimal listing.

## Part B. Upload key, one time
You hold only an upload key. If you lose it, you can request an upload key reset
([app signing](https://developer.android.com/studio/publish/app-signing)). That page also says
you cannot retrieve the app signing key itself.

1. Make a private folder and the key:

   ```bash
   mkdir -p ~/.config/bedjet-local && chmod 700 ~/.config/bedjet-local
   export JAVA_HOME=$(/usr/libexec/java_home -v 21)
   keytool -genkeypair -v -keystore ~/.config/bedjet-local/upload-keystore.jks -alias upload -keyalg RSA -keysize 4096 -validity 10000
   chmod 600 ~/.config/bedjet-local/upload-keystore.jks
   ```

   Pick one strong password and use it for both the store and the key. Avoid backslashes and
   leading or trailing spaces in it: the properties file would mangle them.
2. Write `~/.config/bedjet-local/keystore.properties` with exactly these four keys. `storeFile`
   is the full path: no `~`, no quotes.

   ```properties
   storeFile=/Users/<you>/.config/bedjet-local/upload-keystore.jks
   storePassword=...
   keyAlias=upload
   keyPassword=...
   ```

   ```bash
   chmod 600 ~/.config/bedjet-local/keystore.properties
   ```
3. Back up the keystore and the password in your password manager now.
4. ⚠️ Never put the keystore, the properties file or the password in the repo, a chat or a screenshot.
5. The key is readable by anything that runs as your user on this Mac, CI runner jobs
   included. That is accepted here because it is only an upload key and Play can reset it.

The build reads that file, or the path in `BEDJET_KEYSTORE_PROPERTIES`. If it is missing,
`bundleRelease` stops with a message. It never produces an unsigned bundle. It also refuses a
keystore or properties file that sits inside the repository.

This signing path has not been run: no key existed when it was written. The first run is
yours. If `bundleRelease` fails with the key in place, stop and bring back the one-line error
only: never the properties file, and never `--debug` output.

## Part C. Build the signed bundle
```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
export ANDROID_HOME=~/Library/Android/sdk
cd android && ./gradlew --no-daemon :core:test :app:testDebugUnitTest :app:bundleRelease
```

On a Mac that is busy with other builds, run it through that machine's usual build queue.

Result: `android/app/build/outputs/bundle/release/app-release.aab`. Each later upload needs a
higher version code: add `-PbedjetVersionCode=2` (then 3...). The default is 1.

Every downloaded library is checked against `android/gradle/verification-metadata.xml`. The
release-only steps could not be run when that file was made, because no key existed, so
the first `bundleRelease` may stop with "Dependency verification failed" naming an artifact.
The same can happen on an Android Studio sync. If it does, do not turn verification off.
Bring back the one-line error. The fix is a reviewed change to that file.

## Part D. Internal testing
Steps follow Google's [test setup](https://support.google.com/googleplay/android-developer/answer/9845334)
and [release](https://support.google.com/googleplay/android-developer/answer/7159011) pages.

1. Play Console, your app, **Test and release > Testing > Internal testing**.
2. **Testers** tab, **Create email list**. Name it, add your own Google account, save. Tick the
   list, add a feedback email, **Save changes**.
3. **Create new release**. (If disabled, finish the Dashboard tasks it names.)
4. First release: accept Play App Signing. Upload `app-release.aab` under **App bundles**.
5. Release name: default. Release notes: one line.
6. **Save as draft**, **Next**, **Preview and confirm**. Fix listed errors. **Start rollout**.
7. On the Testers tab, copy the shareable link (the opt-in, "join on the web" link). Google
   says an opt-in link shows only once the app status is "Published".
8. On the phone, signed in to the tester account, open the link. Accept. Tap the Play Store
   link and install "BedJet Local".

Timing, per Google: an internal test "becomes available to testers within minutes". The same
page says a test link "can take several hours" after the first publish. Plan for minutes, allow
hours. Google's pages do not say whether internal releases get a full review. Limit: 100 testers.

## Part E. Rehearse with no bed
Open the app. Settings, **Simulator (no Bluetooth)**. A red SIMULATOR banner shows. Press
everything. Nothing reaches a real bed, OFF included. The simulator is never remembered:
closing and reopening the app always returns to the real bed. Switch it off before the real run.

## Part F. First run on the real BedJet (attended)
Rules: `docs/SAFETY.md` ("Unknown writes are experiments"), `AGENTS.md` rule 2.

### Before you start
- You are in the room. The BedJet is in view.
- You know where its wall plug is. **Unplugging at the wall is the stop and it always works.**
  This unit has no working physical remote.
- The vendor BedJet app is force-closed.
- The Mac daemon is stopped for the whole run (quit BedJetDaemon, or Ctrl-C `bedjet serve`).
  Hand back is not enough: it lasts 5 minutes, then the daemon takes the bed again. The BedJet
  accepts ONE Bluetooth connection at a time. If the app cannot connect mid-run, suspect the
  daemon first.
- Nobody is in the bed.
- An agent session is on hand to write the RESEARCH-LOG entries. No agent sends anything. You
  press the buttons.

### Open these RESEARCH-LOG entries first
Each needs a hypothesis and the question it answers that reading alone cannot. The reversal
for all of them is OFF in the app, else unplug.

| | Experiment | Expect |
|---|---|---|
| a | First Android BLE session and first writes from a phone. Does the phone see a stable address across a power cycle? Do status packets arrive as a 20-byte notification completed by a read, as on macOS? Do the commands already verified from the Mac (`01 02`, `03`, `07`, `01 03`, `01 01`) get the same confirmed result from this phone? | Yes to all |
| b | `01 05` dry, never sent to this unit | Status mode shows dry |
| c | `02 hh mm` timer, never sent to this unit | Countdown jumps to the requested time |
| d | OFF pressed with no fresh reading (link just reopened, or the last reading older than 2 s). This is the case that sends `01 01` to a unit that may already be off. | No change |

### The run
Stop at the first surprise. Press OFF. Unplug if OFF is not confirmed.

1. **Pair.** Settings shows no unit. On the pairing screen, grant Nearby devices. Watch the list.
   Unplug the BedJet at the wall and see which row stops being seen. Plug it back in. Tap that
   row. The app connects read-only for at most 60 s and shows what the unit reports. Check it
   matches the bed (for example off, last fan speed). Tap "This is my BedJet". Write down
   whether one or two rows were listed.
2. **Status only.** The status card shows link connected and the bed's state, no STALE badge.
   Background the app for 10 s and reopen. It should reconnect by itself.
3. **Cool** (already verified from the Mac). Tap Cool. Expect "Sending... waiting for the bed to
   confirm", then "Confirmed by the bed". The fan audibly starts.
4. **Target - / +** and the fan slider (both verified from the Mac).
5. **OFF.** Expect confirmed and the fan stops.
6. **Heat** (verified from the Mac). It asks "Start heat?" first. The unit limits heat to a
   30 minute session by default. While it is heating, tap Target + once: the app asks again
   before sending, because a target or a timer changes how hot or how long it heats. That
   button says "Yes, send it", not "Start heat". Then OFF.
7. **Timer** (experiment c). Start Cool. In the Timer section leave it at 1 h 0 min and tap
   **Set timer**. The app offers at most the bed's own maximum for the mode. It first asks for the
   at-the-bed confirmation: "I am at the bed, send it". Expect confirmed and the countdown at
   the requested value. If it says NOT CONFIRMED, note exactly what the status card shows and
   stop. The app refuses a timer within one minute of the time already remaining, because it
   could not tell that the bed obeyed.
8. **Dry** (experiment b). Same at-the-bed confirmation. In Dry the status card may say "The
   bed reported something unexpected (1)". That is known (RL-015): write it down, it is not a
   stop. Then OFF.
   The app stops asking for the at-the-bed confirmation for the timer, and for dry, only after
   this unit has confirmed that command once. Forgetting the unit resets both.
9. **A preset** (for example "Cool down"). Then OFF.
10. **Reconnect** (experiment a). Unplug and replug the BedJet, reopen the app. It must
    reconnect without re-pairing. If it cannot find the unit, the address is not stable. Stop
    and record it.
11. **Release the slot.** Lock the phone or leave the app, wait 10 s, open the vendor BedJet app
    and confirm it can connect. The app lets go about 5 s after it leaves the screen.
12. **OFF and the keyboard.** In Settings, tap the daemon address field. OFF must stay visible
    above the keyboard.

### After the run
Each observation goes into its RESEARCH-LOG entry. The PROTOCOL.md rows for `01 05` and
`02 hh mm` are promoted only if observed, by PR.

## What the result messages mean
| Message | Meaning |
|---|---|
| Confirmed by the bed | The unit reported the new state. Done. |
| The bed already reports this; nothing was sent | The unit already had that state. No write was made. |
| Nothing was sent | The app refused before writing. The bed is unchanged. |
| PARTLY DONE | A preset changed the bed, then stopped before a later step. Read the status card. |
| NOT CONFIRMED | Sent, and the bed may have obeyed. Press OFF, use the BedJet app, or unplug. |

## If it cannot connect
- Something else holds the one connection. Hand back the Mac daemon. Force-close the BedJet app.
- Bluetooth is off, Nearby devices was denied, or the unit is out of range or unplugged.
- The app cannot yet tell busy from absent, so these look the same on screen. Under the banner
  it shows what the phone's Bluetooth itself reported.

## Known limits
- The Bluetooth code has never run on a phone. The attended run is its first test.
- OFF can wait up to about 10 s behind a command already on the air, and longer if the link
  has to reopen. The wall plug is the stop that never waits.
- Before a BedJet is chosen there is no OFF button, because nothing can be sent at all.
- Open follow-ups are in issue #60.

## Never
- Do not publish beyond internal testing. No closed, open or production track.
- Do not commit keys, the properties file or passwords. Do not paste them anywhere.
- The app never needs internet. If it ever asks for it, stop.
