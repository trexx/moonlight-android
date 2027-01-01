# Hardware testing checklist

Everything here builds and passes static verification, but the features added in
`f5d6b07e` ("Last changes from Noir") touch input, audio and decoder paths that can only be
properly exercised on real hardware against a real host. This file tracks what still needs
to be checked and on what.

Tick items off as they are verified, and note the device and host they were verified on.
Anything found broken should be recorded here with the symptom before it is fixed, so the
same case gets re-tested afterwards.

**Legend:** `[ ]` untested · `[x]` verified · `[!]` failed, see note

---

## Test environments

| # | Device | Android | Host | Notes |
|---|---|---|---|---|
| A | *(fill in)* | | | primary Android TV box |
| B | *(fill in)* | | | phone/tablet, for touch + on-screen keyboard |

Record which environment each result came from — several of these behave differently on TV
versus touch devices, and the audio work is Android TV specific.

---

## 1. In-stream game menu

Entry points changed, so the first two are the important regression checks rather than
feature checks.

- [X] **Back opens the menu** instead of ending the stream.
- [X] **Disconnect** in the menu actually ends the stream and returns to the app.
- [X] **Cancel** dismisses and returns to the stream with input still working.
- [ ] **Holding Start on a controller opens the menu.** (This replaced the direct mouse
      emulation toggle.)
- [ ] **Mouse emulation toggle inside the menu** still works and still shows its toast. It now
      lives one level down, under **Controllers**, and still appears only when the menu was
      opened by holding Start — opened with Back there is no device to supply it.
- [ ] **The Controllers row is absent** when the menu is opened with Back on a box with no pad
      attached and no adapter claimed. Offering a row that leads to a screen holding only
      "Back" is what `GameMenuLayout.hasControllerOptions()` exists to prevent; the JVM test
      pins the decision, but only hardware shows the row.
- [ ] **Back walks up one level at a time.** From Controllers → Headphone audio → volume,
      hardware Back should reach the root in three presses rather than dropping to the stream
      on the first. Check the **Back row** and the **hardware button** separately: the row
      runs the option, the button runs the dialog's cancel listener, and they are different
      code paths.
- [ ] **No menu row runs the wrong action.** Dispatch was by label text and is now by row
      index; the Back rows are the first case of two rows sharing a label. Select each Back
      row and confirm it goes up rather than running the first matching row's action.
- [X] **Toggle Performance Overlay** works mid-stream, and works **repeatedly** — on, off,
      on again. This is the whole point of the feature.
- [X] With the **performance overlay setting enabled**, the overlay is visible from stream
      start. (Deliberate deviation from upstream PR #1219, which deletes the setting.)
- [ ] **Toggle On-screen Keyboard** from the menu opens the IME, and opening it twice running
      closes it the second time. Re-check: this moved off the deprecated
      `InputMethodManager.toggleSoftInput()` — which declined the request depending on focus and
      flipped blind — onto `WindowInsetsController.show`/`hide` driven by `imeWasVisible`, so it
      now asks for a state rather than a flip and can no longer desync. It still runs behind
      `GameMenu.runWithGameFocus`, so watch for it firing while the dialog still has focus. This
      used to do nothing at all on a fresh install — it needed the since-removed "Soft keyboard
      text input" setting — so check it on freshly cleared app data, not just a configured
      device.
- [X] **The d-pad drives the keyboard, not the stream behind it.** This is the fix for the
      original symptom: navigation used to move focus in the game while the keyboard sat
      there unfocused. `StreamView.onKeyPreIme()` now stands aside while
      `imeVisible` is set.
- [ ] **Typed text reaches the host**, including a multi-byte character, swipe typing and
      autocorrect — those go through `commitText` rather than key events.
- [X] **The IME never goes fullscreen on either box, so no flag is needed to stop it.**
      `IME_FLAG_NO_EXTRACT_UI` was carried for years and has been dropped: it suppresses the
      extracted-text field an IME shows *while fullscreen*, which never happens here, so it had
      nothing to suppress. The platform documents it as discouraged and names
      `IME_FLAG_NO_FULLSCREEN` as its replacement — but that would have nothing to prevent either.
      If a device ever does show a fullscreen IME over the stream, `IME_FLAG_NO_FULLSCREEN` is the
      flag to reach for, not `NO_EXTRACT_UI`.
- [X] **`TYPE_TEXT_FLAG_NO_SUGGESTIONS` does nothing on Gboard here — do not re-add it.** It was
      set to ask the IME to stop composing, autocorrecting and auto-capitalising, and made no
      observable difference on the supported boxes. It has been removed rather than left in place
      looking like it does something. `ImeComposition` is what actually handles composed text, and
      it does so correctly, so nothing is lost. The lever that would work,
      `TYPE_TEXT_VARIATION_VISIBLE_PASSWORD`, takes Gboard's voice key and glide typing with it.
- [ ] **Nothing typed at a game reaches the keyboard's dictionary.** `IME_FLAG_NO_PERSONALIZED_LEARNING`
      is now set. Type a nonsense word into a game, then start typing it in a different app and
      confirm it is not suggested.
- [ ] **Voice dictation reaches a game.** Gboard's mic sends interim results as composing text and
      the final phrase as a commit, so it now arrives as real keystrokes rather than UTF-8 only.
      Dictate a short phrase into a game's chat box. Watch for it arriving twice, arriving as the
      partial phrase, or taking so long to type out that it looks stuck — a long phrase is one
      commit paced at 25 ms a keystroke.
- [ ] **Typed text reaches a *game*, not just Steam Big Picture.** This is the whole point of
      `TextKeyPlanner`: text used to leave only as `LiSendUtf8TextEvent`, which the host injects
      as Unicode character input. Chromium-based UIs consume that; DirectInput and Raw Input
      games never see it. Test in an actual game's chat box or name field, not in Big Picture.
- [ ] **Capitals and shifted punctuation arrive as themselves** — `!@#$` rather than `1234`, and
      `A` rather than `a`. Shift is sent as a real key press, not only as the modifier byte.
- [ ] **A run of capitals** (`HELLO`) arrives intact. Shift is held across the run rather than
      tapped per letter, so a dropped release shows up here first.
- [ ] **Shift is not left stuck on the host.** Type a capital, then immediately type lowercase,
      then press a few gamepad buttons. Everything after a stuck shift arrives modified.
- [ ] **Enter sends** in a game's chat box, and **Tab** moves between fields. Both used to go
      out as text characters that nothing acted on.
- [ ] **Emoji and CJK still arrive** in something that accepts them. They have no key, so they
      still take the UTF-8 fallback — the path must not have been lost.
- [ ] **A doubled letter arrives twice.** Type `hello` and `aaa`. Keystrokes now overlap - the
      next key goes down 10 ms after the last rather than waiting 25 ms for its release - and the
      one thing that must never overlap is a key with itself, because the host would read two
      presses as one long one and type a single letter.
- [ ] **A long phrase arrives in a fraction of the time, and intact.** `the quick brown fox jumps
      over it` measured 1625 ms serial against 345 ms paced. Dictate or type something that long
      and watch for dropped or reordered characters rather than for the clock.
- [ ] **Capitals survive the overlap.** Shift is a barrier in the timeline, so nothing may start
      before it goes down or finish after it comes up. A lowercase letter appearing in the middle
      of `HELLO`, or a stray capital after it, means the barrier leaked.
- [ ] **Typing continuously loses nothing.** A commit arriving mid-drain is appended after
      whatever is still going out rather than merged into it. Type fast, or swipe several words in
      a row, and check the host's text matches character for character.
- [ ] **A game still sees each keypress.** The 25 ms dwell is unchanged, but two keys can now be
      down at once, which no previous version of this path ever produced. Worth one check in a
      game that acts on key-down rather than on text.
- [ ] **A mixed commit arrives in order.** Type `café ok`: the accented character travels by
      text and everything around it by key, so the failure mode is the host assembling it as
      `caf ok` + `é` at the end.
- [ ] **Autocorrect and swipe typing still behave.** Both replace what was just typed, so they
      exercise commit and deletion back to back against `ImeTextBuffer`.
- [X] **Text appears on the host as it is typed, not a word at a time.** Composing text counts
      towards the intended state, so each keystroke sends the one character that changed. Measured
      on the Shield against Big Picture's search box: `hello` used to leave the field empty until
      space was pressed.
- [ ] **Backspace over a finished word costs one backspace, and takes effect at once.** This is the
      fault the reconciling model was written for: Gboard implements it by deleting the whole word
      and re-composing it a character shorter, which used to go out literally as five backspaces
      and four retyped letters. Measured before this change: the host held `hello` while Gboard had
      re-composed `hell`, so the press appeared to do nothing at all. Type a word, commit it with a
      space, then backspace twice — the second press must remove a character promptly.
- [ ] **Holding backspace keeps up.** The old cost per press was around 120 ms of queued
      keystrokes against a key repeating perhaps thirty times a second, so the queue could never
      drain and the host ended up with duplicated and truncated text. Hold it down over a sentence
      and confirm the host follows.
- [ ] **Autocorrect replaces rather than rewrites.** Type a word the keyboard will correct and
      watch what the host receives: it should be backspaces to the point the two words diverge and
      the rest typed, not the whole word deleted and retyped.
- [ ] **Backspace deletes on the host** (approximated as backspaces, so watch for it over- or
      under-deleting after autocorrect).
- [ ] **Backspace deletes rather than types.** The reported symptom was the opposite: pressing
      backspace made the last word appear again. `BaseInputConnection` keeps composing text in a
      scratch `Editable` and, outside full-editor mode, flushes it back into the view as key
      events the moment composition ends — which is exactly what an IME does when you backspace
      out of a word. `StreamView` now intercepts `setComposingText`/`finishComposingText` so
      nothing is ever left in that buffer. Type a word, press backspace, and confirm one
      character goes and none arrive.
- [ ] **A word finalised without being committed still arrives.** Type a word and move focus or
      press Enter rather than typing a space — some IMEs finalise with `finishComposingText`
      instead of `commitText`, and that path now carries the text itself.
- [ ] **A word is not typed twice.** The common IME sequence is compose, commit, finish; the
      commit supersedes the composition, so finishing afterwards must send nothing.
- [ ] **Backspace by key event keeps the model straight.** Some IMEs delete with a `KEYCODE_DEL`
      key event rather than `deleteSurroundingText`, which bypasses the deletion callback entirely.
      The host has already lost the character by the time we hear about it, so the model has to
      forget it on both sides at once or the next comparison types it back. Type an emoji,
      backspace over some plain characters before it, then backspace over the emoji and confirm it
      still takes one character rather than two, and that nothing reappears afterwards. A *held*
      backspace is known to drift — the host repeats at its own rate — so test taps, and note what
      a hold does.
- [ ] **Backspace after an emoji deletes one character, not two.** The IME counts in UTF-16 code
      units and a surrogate pair is two of them; `ImeTextModel` counts the difference in
      characters, so one press removes the emoji whole. Then reopen the keyboard over text already
      on the host and backspace again: the model forgets on dismissal, so it can only delete what
      it put there — it will not reach back into text it never sent.
- [ ] **The echo shows the line you are typing**, on a strip sitting directly on top of the
      keyboard. This is why the video is not moved or shrunk to clear the keyboard: the problem was
      never seeing the picture, it was seeing what you are entering.
- [ ] **The strip and the host's field agree, character for character.** They should, by
      construction — the strip shows the same line the model drives the host towards, and every
      keystroke is worked out by comparing against it. Type into something whose field you can see
      (Big Picture's search box works) and check the two never diverge, including through a
      backspace and an autocorrect.
- [ ] **A dictated phrase appears in the strip as it forms**, since interim voice results arrive as
      composing text and composing text now counts.
- [ ] **The strip empties when the field does.** Backspace a line away and confirm the strip goes
      with it rather than holding the last word.
- [ ] **The echo sits above the keyboard, not behind it**, on both boxes and at whatever height
      Gboard chooses — it follows `WindowInsets.Type.ime()` rather than a fixed offset. Check with
      the emoji picker open too, which is taller.
- [ ] **The echo goes away when the keyboard does.**
- [ ] **A long dictated phrase keeps its tail visible.** Speak past a screen width and confirm the
      end stays on screen — that is where the cursor is.
- [ ] **No frame cost while typing.** The echo is a translucent layer like the overlays, which
      §14 measured as free on the Shield, and it redraws on IME callbacks rather than per frame.
      Harvest `globalVideoStats` from the end-of-stream summary with and without a burst of typing.
- [ ] **Back dismisses the keyboard** rather than opening the game menu or ending the stream.
- [X] **Input returns to the host once the keyboard is dismissed.** The important regression:
      `imeVisible` is driven by the window insets listener, so if it ever sticks on, *all*
      keys and gamepad buttons stop reaching the host. Press the d-pad and several controller
      buttons after closing the keyboard and confirm the game sees them.
- [ ] **Gamepad buttons still reach the host during normal play**, with the keyboard never
      opened. Every button now passes through `onKeyPreIme` on its way out.
- [ ] **Right-click does not open the menu.** Mouse-sourced `KEYCODE_BACK` is intercepted in
      `Game.handleKeyDown`/`handleKeyUp` before `onBackPressed()` is reached — verify with a
      real mouse, and confirm right-click still registers as a right button press on the host.
- [ ] **The soft keyboard never appears on its own.** Start a stream, exit, start another,
      several times over. This was intermittent before `.Game` gained
      `windowSoftInputMode="stateAlwaysHidden"`: `StreamView` always reports itself as a text
      editor, so with no state policy the framework was free to restore the IME on focus gain.
      Then confirm the menu entry still *opens* it — `stateAlwaysHidden` governs focus gain
      only and must not have disabled explicit shows.
- [ ] **Pointer capture survives focus loss.** With a mouse attached, open the game menu,
      dismiss it, and confirm the host cursor does not stop at the screen edges. Nothing in
      the PiP/multi-window removal should have touched `onWindowFocusChanged`, and this is the
      check that proves it.
- [ ] **No multi-window.** The stream opens fullscreen with no system bars, and they stay
      hidden after opening and dismissing the game menu. On a phone, split-screen is refused.

### Special keys

Each of these exercises modifier accumulation in `sendKeys()`, so test on the host rather
than assuming. Multi-key combos are the ones worth the time.

- [ ] ESC
- [ ] F11 (toggle full screen)
- [ ] Alt+Enter (toggle full screen)
- [ ] Alt+F4 (closes the focused window)
- [ ] Ctrl+V (pastes)
- [ ] Ctrl+Shift+Esc (opens Task Manager) — three keys, worst case for modifier ordering
- [ ] Win (opens Start menu)
- [ ] Win+D (switches to desktop)
- [ ] Win+G (opens Game Bar)
- [ ] Win+Shift+Left (moves window to the left display) — needs two displays
- [ ] Shift+Tab (opens the Steam overlay, in a Steam game)

> Sunshine masks the high byte off the key code, so a wire-encoding mistake here would not
> show up against Sunshine. If a host other than Sunshine is available, retest a couple of
> these against it.

---

## 2. Switch Pro Controller over USB

This driver only engages with **both** "Xbox 360/One USB gamepad driver" **and** "Override
native Xbox gamepad support" enabled, because Android's `hid-nintendo` already claims the
pad. Test both configurations — the second block is the regression check.

**With the USB driver active:**

- [ ] All buttons map correctly (face, shoulders, triggers, sticks-as-buttons, D-pad,
      +/−/Home/Capture).
- [ ] **Both sticks cover their full range and centre correctly.** This is the real test of
      the SPI flash calibration parsing — bad parsing shows up as a dead zone that is too
      large, a range that clips early, or a drifting centre.
- [ ] Rumble fires from the host.
- [ ] **Gyro reaches the host** and moves in the right direction on all three axes.
- [ ] **Accelerometer reaches the host with the right magnitude.** At rest, one axis should
      read approximately **9.8**, not 1.0. Noir's driver reported g where `Limelight.h`
      specifies m/s²; that was fixed during the port and this is the check that confirms it.
- [ ] Motion is usable in practice — e.g. motion aiming in an emulator such as Cemu, Yuzu or
      Ryujinx.
- [x] **Unplug and replug mid-stream: the controller comes back, and the app does not leak the
      USB interface or crash.** *Verified on the Shield, 2026-08-19, cabled Xbox One pad, six
      cycles in one session - three with pad audio on.* Each one:

      ```
      Wired: device is gone; stopping audio
      USB device detached: /dev/bus/usb/001/0NN
      Removed controller: N
      Controller number 0 is now available
      Wired: device opened            (on replug)
      Assigned as controller 0
      ```

      The controller number returned to 0 every time, so nothing leaked - the number in
      `Removed controller: N` is the monotonic device id, which is meant to climb. With audio on,
      `Wired: audio stopped` and `Audio returned from the pads; local output reopened` followed
      without intervention. Errors were bounded at two to seven `LIBUSB_ERROR_NO_DEVICE` inside the
      same second as each unplug and then stopped: no spin. Crash buffer empty throughout.

      Before the detach handling this had *failed* -
      nothing noticed a cabled pad going away at all, so the claim, the controller number and the
      native driver all survived the unplug.

      - Unplug mid-stream with audio off. `USB device detached` must appear, then
        `Removed controller: N` and `Controller number N is now available`. Replug: input works.
      - Unplug mid-stream with **pad audio on**. The same, plus `Wired: device is gone; stopping
        audio` and no repeating USB errors after it, and the stream's audio returns to the TV.
      - **Repeat three or four times in one stream.** This is the leak check: controller numbers
        must not climb, and `Wired: device opened` must appear once per replug.
      - Unplug between streams, and with the app backgrounded.
      - Unplug the **dongle** mid-stream with a pad paired to it, for the parallel map.
      - `adb shell dumpsys dropbox --print data_app_crash` stays empty throughout. Tearing the
        driver down from its own read thread would be a self-join, and it would land here.
- [ ] **Buttons, sticks and motion all still work after the read-loop buffer was hoisted.**
      The USB read now reuses one ByteBuffer instead of allocating per read. handleRead()
      only uses absolute get(int), so nothing should carry between reads — but this landed
      without a controller to test on, and a stale or mis-windowed buffer would show up as
      stuck inputs or garbage motion.

**With "Override native Xbox gamepad support" off (default):**

- [ ] The controller still works through the kernel `hid-nintendo` path exactly as before,
      with buttons and sticks but no motion. This must be unchanged for existing users.

### Suspected defect: the Y extents are measured from the wrong centre

Found by inspection while flattening `StickCalibration`, not by anyone playing. Recorded
rather than fixed, because telling a real defect from a harmless quirk here means feeling
the stick.

`applyCalibration()` derives each axis's usable extent as 70% of its calibrated range. For X
it measures from the stored centre. For Y it measures from the raw `yCenter` out of flash —
but the stored Y centre is `0x1000 - yCenter`, because the Y axis is inverted on the way in.
The two agree only when `yCenter` is exactly `0x800`; otherwise both Y extents are off by
`1.4 ×` the centre offset, one too large and one too small.

A pad whose flash Y centre sits at `0x700`, say, would get Y extents skewed by ~358 counts
against a nominal 1792 — a fifth of the range.

What makes it hard to see: `apply()` only ever widens. An extent that comes out too small
heals itself the first time the stick is pushed to that corner, and after that the axis is
correct. An extent that comes out too large never shrinks, so that direction stays sluggish
for the whole session — full deflection never quite reaches 1.0.

- [ ] **Push each stick to all four corners and confirm both axes reach full deflection.**
      Compare Y against X on the same stick, and the left stick against the right. A Y axis
      that reads short in one direction only, and stays short, is this.
- [ ] If it reproduces, log the flash `yCenter` for the affected pad before changing the
      formula — a pad centred at `0x800` cannot show the bug, so a clean test says nothing
      until you know what its centre actually is.

---

## 3. Low latency audio output (AAudio)

The setting is off by default, but since section 44 a box that denies AudioTrack the fast path
gets AAudio without it. On the Homatics, "setting on" below therefore describes the default, and
turning the setting off no longer avoids AAudio there.

- [X] **Setting off, on a box that grants AudioTrack the fast path: audio behaviour is
      unchanged.** No change in latency, no change in device selection. *(Ticked before section
      44, when it held for every box. Section 44 has the check that repeats it on the Shield.)*
- [x] Setting on, **stereo**: audio plays, and stays in sync across a long session — 30+
      minutes — with no dropouts, crackle or drift. *(Verified on the Homatics Box R 4K.)*
- [ ] Setting on, **5.1 or 7.1**: **every speaker produces sound.** Use Windows'
      per-speaker test (Sound → Speakers → Configure → Test). This is the exact check that
      exposed the silent-surround-channels bug in ClassicOldSong #567.
- [ ] Setting on, **route change mid-stream**: unplug/replug HDMI, change HDMI mode, or switch
      audio output. Audio must recover, and the stream must not hang at "Waiting for audio
      stream establishment". Recovery happens natively — `errorCallback()` in
      `aaudio_renderer.c` reopens the stream on `AAUDIO_ERROR_DISCONNECTED` — so the pass
      condition is `Recovered AAudio stream after device disconnect` in logcat, with a sane
      frame buffer size on the line. **This is the check that matters most**, because if native
      recovery fails there is now no second line of defence: the session stays silent until the
      next stream, and on the Homatics turning the setting off does not avoid it. That is
      deliberate, but it makes this path the one that has to work.
- [ ] Setting on, **leave a stream and start another, ten times**, on the Shield with a display
      mode switch in play. Leaving switches the mode back, which disconnects the audio output just
      as the session is torn down. On 2026-12-29 that crashed the app once in five exits
      (`Fatal signal 11`, fault address `0x30`, thread `AudioTrack`), because cleanup freed the
      renderer while the recovery thread was still reopening the stream. Cleanup now waits for it.
      Must hold: no crash, and leaving does not feel slower. Sound must also be there in every one
      of the ten: starting a stream disconnects the output twice, and a second disconnect landing
      while the first was still being recovered used to be ignored, leaving the stream silent.
- [ ] Setting on, **surround below Android 12L** (API 32) if such a device is available:
      must fall back to AudioTrack rather than opening a stream with an undefined layout.
- [ ] Under load — packet loss, decoder pressure — audio does not stutter. Two independent
      reports of unplayable stuttering exist against the implementation this replaces, so it
      is worth deliberately stressing.
- [ ] **Continuous audio off: behaviour is unchanged.** *(Audio settings, off by default.)* The
      launch request must carry `continuousAudio=0` and the Sunshine log must not report the
      request. This is the check that matters — the default path stays exactly as it was.
- [ ] **Continuous audio on: the stream stays open through silence.** A **Windows** host then
      encodes silence rather than sending nothing while nothing is playing. Leave the host silent
      for 30 s, then resume audio: no gap, glitch or resync on the first sound back, and
      `Client requested continuous audio` in the Sunshine log from the connect. Linux and macOS
      hosts parse the flag and ignore it, so unchanged behaviour there is expected, not a failure.

> **Measured, and the Homatics is an affected device.** This file previously said the latency
> win was unconfirmed because no device on hand showed the symptom. That was an assumption, and
> it was wrong — it predates the granted-configuration readback, which disproves it outright.
>
> On the **Homatics Box R 4K**, AudioTrack is *denied* the fast path: AudioFlinger reports
> requested flags `00000004` against output flags `00000002`, and the track lands on Android's
> deep-buffer output — `PERFORMANCE_MODE_NONE`, a 1924-frame buffer, **169.6 ms** of measured
> output latency. AAudio on the same box, same stream, back to back, is granted `LOW_LATENCY`
> and `EXCLUSIVE` and measures **22.6 ms**. That is a 147 ms difference.
>
> On the **Shield TV** the picture is the opposite and stands on its own: AudioTrack *is*
> granted the fast path, the two paths differ by 2.5 ms, and AAudio costs two stream rebuilds
> and an order of magnitude more discarded audio for it. Keep the feature for the Homatics, not
> for that box.
>
> **The consequence:** with `DEFAULT_ENABLE_AAUDIO` false, the Homatics shipped with roughly
> 170 ms of audio latency by default, fixable only by a setting most users will never find.
> `LowLatencyAudioRenderer` now reads back the mode AudioTrack was granted and switches to AAudio
> when it is not the fast path. The default itself stays false, because AAudio is slightly worse
> on the Shield. Not yet confirmed on either box; section 44 has the checks.
>
> Source: commit `810858bf` on `feature/audio-observability`, which also carries the output
> latency instrumentation the measurement depends on. That instrumentation is **not** on main, so
> reproducing these numbers here means building that branch. Main logs only the granted buffer
> size and performance mode, on the `Audio track configuration` line.

---

## 4. Backport regression checks

Small changes, but each touches a path that is easy to break silently.

- [ ] **Xbox Series S/X pad over USB** (PID `0x0b05`/`0x0b12`/`0x0b13`) initialises and
      reports input. Previously inert.
- [ ] **8BitDo Xbox-compatible pad over USB** is claimed and works.
- [ ] **PowerA Pro (Switch)** maps correctly. It reports no VID/PID, so it is matched on the
      device name `"Lic Pro Controller"` — confirm the name matches on the device to hand,
      since a rename would silently disable the mapping.
- [x] **Xbox Wireless Adapter still works.** The USB claim chain gained a branch; confirm
      no regression to the existing dongle path, including multiple controllers.
      *Verified on the Homatics Box R 4K Plus (adapter `045e:02e6`): claims, loads firmware,
      brings the radio up, and an already-paired controller reconnects on its own.*
- [ ] **"Pair Xbox Wireless Controller" in the game menu.** Only appears when an adapter is
      claimed and running — check it is **absent** with the adapter unplugged, and with the
      "Xbox 360/One USB gamepad driver" setting off. When selected, the adapter's LED must
      start blinking (`Pairing enabled` in logcat) and a controller must be able to pair.
      This exists because the adapter's physical pairing button is dead on at least one unit,
      so open the menu with the **TV remote's Back button** — needing a working pad to reach
      the thing that pairs a pad would defeat the point.
- [ ] **Pairing mode does not disturb a connected pad.** Trigger it while a controller is
      already connected, and trigger it twice in a row.
- [ ] **Gamepad rumble still works.** The phone-vibrator fallback was removed along with the
      other phone-only fallbacks, but the `VIBRATE` permission had to stay, because
      `InputDevice.getVibrator()` goes through the same `Vibrator` API. If that permission were
      ever dropped, gamepad rumble is what breaks — so this is the check that guards it.
- [ ] **Gamepad gyro still reaches the host** on a pad that has one (DualSense/DualShock). The
      device-IMU fallback and its axis-swizzle are gone; a real pad reports in its own frame
      and needs no correction.
- [ ] **`isExternal()` now trusts the platform.** The hardcoded overrides for Shield *Portable*,
      Tinker Board, Archos Gamepad 2, XPERIA Play and the Logitech G Cloud are gone, and that
      answer feeds two things. On the **Shield TV**: the remote's Back button must still leave the
      stream (`shouldIgnoreBack()`), and a paired controller must still report battery to the host
      (`LI_CCAP_BATTERY_STATE`). Check with the TV remote alone, and with a pad also connected.
- [ ] **The settings screen renders** with `checkbox_enable_pip`, `checkbox_vibrate_fallback`,
      `seekbar_vibrate_fallback_strength` and `checkbox_gamepad_motion_fallback` all removed —
      a dangling preference key would crash it or leave a dead row.
- [ ] **`+` on a hardware keyboard types `+`** on the host, not `=`. Test on a layout where
      `+` is its own key rather than Shift+`=`.
- [ ] **HEVC on Amlogic hardware** (Onn 4K Plus, Chromecast 4K, or a Fire TV Cube): stream
      HEVC with deliberate packet loss and confirm no artifacts or decoder hang. On Fire TV
      specifically, confirm RFI is still enabled — check logcat for
      `Enabling HEVC RFI on confirmed-safe Amlogic device`, since that path is the one at
      risk of having been regressed.
- [ ] **Game Mode:** on Android 13+, connect and confirm the stream starts. On a device with
      a partial `GameManager` (Meta Quest, some OEM builds), confirm it no longer crashes.

---

## 5. Stream decryption (Mbed TLS PSA API)

Audio is the only stream encrypted with AES-CBC — video, control and RTSP all use AES-GCM.
When CBC breaks, the picture is perfect and only the sound disappears, with no error shown
to the user, so this needs checking explicitly rather than assuming "video works" means
crypto works.

Since the PSA migration (upstream `518b244`) every one of those paths was rewritten, not
just the CBC one, so this section now has to prove out GCM as well. Both directions matter:
GCM decrypt no longer shuffles the tag and ciphertext around in place, and GCM encrypt is
what carries Gen 7+ input to the host.

Requires a paired host actually streaming. The failure mode is silent, so run the log check
rather than trusting your ears alone: a host sending no audio at all looks identical.

- [ ] **Sound is present**, and stays in sync over a long session.
- [ ] **No decrypt failures.** Native `moonlight-common-c` logging is not stripped in release
      builds, so this works on a normally signed release APK:
      ```bash
      adb logcat -d | grep -a "Failed to decrypt audio packet"   # must return nothing
      ```
      Note the Homatics ships with `persist.log.tag=S`, which silences the whole main
      buffer. Clear it first (`adb shell setprop persist.log.tag '""'`) and put it back to
      `S` afterwards, or this check silently passes whatever the truth is.
- [ ] **Audio is reaching the HAL**, not merely decrypting:
      ```bash
      adb shell dumpsys media.audio_flinger | awk '/name AudioOut_D,/,/Hal stream/' \
        | grep -E "Standby|Frames written"
      ```
      `Frames written` must advance between samples and `Standby` must be `no` while
      streaming. A started-but-starved AudioTrack is exactly what the CBC padding bug
      produced.
- [ ] **Keyboard and mouse input still reach the host.** This is the GCM encrypt direction. The
      older CBC input path no longer needs checking: only hosts before 7.1.431 used it, and
      `moonlight-common-c` dropped them in `cd0f2f6`.
- [ ] **Decrypt-failure counters read zero.** The end-of-stream summary now ends both RTP
      lines with a decrypt-failed count, and the overlay shows a line only when one is
      non-zero — so on a healthy stream that line should be *absent*, not zero. To prove the
      counter actually moves, remove `PSA_WANT_ALG_CBC_PKCS7` from
      `moonlight_mbedtls_config.h`, rebuild, and confirm the audio count climbs.
- [ ] **Nothing fails only at stream start, and only sometimes.** PSA keeps its key slots in
      globals that each stream thread first touches on its own, which is why the config
      enables `MBEDTLS_THREADING_C`. A race there would not be a clean failure: it would be
      an occasional stream that decrypts nothing, or one stream of the several, and it would
      come and go between launches. Start and stop a stream ten or so times rather than
      trusting one long session, since a single good session says nothing about this.

### Stream encryption setting

Encryption is now chosen explicitly instead of being decided by `hasFastAes()`. What the
client asks for is only half the negotiation — the host can still require it — so check the
log rather than assuming, per the commands above.

- [ ] **Audio only (default):** audio encrypted, video not.
- [ ] **None:** no encryption requested. If the host requires it anyway, expect
      `Enabling audio encryption by host request despite client opt-out` — that line appearing
      is proof the opt-out path works, not a failure.
- [ ] **Audio and video:** both encrypted, and the stream still performs acceptably. On
      hardware without AES acceleration this is the setting the warning is about.
- [ ] **The warning appears in settings** on a device where `hasFastAes()` is false, and the
      option remains selectable rather than disabled.
- [ ] Audio still works across all three, since changing this changes which cipher path runs.

---

## 6. Fixes ported from moonlight-vplus and xone

Four fixes re-implemented from the two more active forks. None is verifiable on CI — the
first needs a host and induced packet loss, the middle two need Xbox hardware, the last needs
a display running a fractional refresh rate.

### Decoder hang reporting

The wait for an input buffer was unbounded, so a genuine hang spun forever and was only ever
reported once the user quit — which also meant an ordinary quit after a few seconds of
backpressure recorded a decoder crash that never happened. The wait is now bounded at 5 s and
the shutdown path returns before the timing checks.

- [ ] **Quitting during heavy packet loss records no crash.** Induce sustained loss until the
      picture freezes, then quit from the game menu. Check
      `adb shell dumpsys dropbox --print data_app_crash` and confirm no new
      `DecoderHungException`. This is the false positive the fix removes.
- [ ] **A real hang is now reported while streaming.** Harder to provoke deliberately; if a
      decoder ever wedges mid-stream, the stream should end with a `DecoderHungException`
      after ~5 s rather than sitting on a frozen picture indefinitely. **This is a behaviour
      change** — streams that previously froze forever now terminate with an error. This covers a
      decoder that stops *taking* frames. One that takes them and returns none is section 45's.
- [ ] Ordinary stream exit is unaffected, and leaving does not add to `Input dequeues over 20 ms:`
      in the summary.

### GIP rumble levels

Both Xbox rumble paths sent levels above the protocol maximum. MS-GIPUSB v20240916 §3.1.5.6.1
specifies every motor level as "Percentage, 0 – 100% (0x00 to 0x64)". The wireless path sent
up to 127; the wired path was worse, because `short` is signed in Java and `>> 9`
sign-extended — it climbed to 63 across the bottom half of the range, then jumped to 192 at
the midpoint and reached 255 at full strength.

What the firmware *did* with those out-of-range values is unverified. Clamping is the likely
behaviour, which would mean the wired pad was effectively at full rumble for anything above
half strength.

- [ ] **Wired Xbox One/Series pad: rumble still reaches full strength**, and no longer jolts
      at the halfway point of a ramp. A game with variable force feedback (racing games are
      easiest) shows this best.
- [ ] **Wireless pad via the adapter: same check.** It had no discontinuity, only a ceiling
      27% too high, so expect a subtler change than the wired path.
- [ ] **Wired and wireless now feel the same** at the same in-game intensity. They did not
      before, and that is the clearest single check that both paths are right.
- [ ] Trigger rumble (impulse motors) tracks the same way on a pad that has them.
- [ ] **Rumble lasts as long as the game asks.** Hold the vibration button of a gamepad test page in the
      host's browser for three seconds: the pad rumbles for three seconds and then stops. Each command used
      to run for 0.2 s, and the host only sends one when a level changes. Also leave a stream while the pad
      rumbles, once on the adapter and once on a cable: it must stop.
- [x] **An Elite Series 2 on the adapter rumbles.** *Shield, 2027-01-01, `0b00`, firmware 5.23.6.0:* only
      with no profile light on. With a profile selected the pad acknowledged the same commands and kept
      its motors still: that profile has its vibration strengths at 0. The game menu shows this, see
      section 47; look there before looking at the driver. In a debug build, `Rumble sent` followed by `Acknowledged:
      command 0x09` in logcat means that the pad got the command.
- [ ] **The triggers stay still** on a pad with impulse triggers while only the grips rumble, and after.

### Duplicate controller over the wireless adapter

A retransmitted association request allocated a second WCID and built a second `Controller`
for one physical pad, so it could appear twice in Moonlight with only one copy receiving
input, and repeated retries could exhaust all 16 slots.

- [ ] **Pair a controller and confirm exactly one appears.** Repeat several times, and try to
      provoke a retransmission by powering the pad on at the edge of adapter range.
- [ ] **Disconnect and reconnect the same pad.** It must associate again — the address slot is
      cleared on disconnect, and getting that wrong would lock the pad out until replug.
- [ ] Four pads still pair and work simultaneously.

### Display refresh rate

`setClientRefreshRateX100` truncated instead of rounding, sending 5993 for a 59.94 Hz mode.

- [ ] On a display running **59.94 Hz** (or 23.976/29.97), confirm the host is told 5994 and
      that pacing is unchanged or better. Harvest `globalVideoStats` from the end-of-stream
      summary rather than reading the overlay, and compare overlay-on with overlay-on.
- [ ] **Leaving a stream switches the TV mode once, not three times.** On the Shield with the home
      screen at 59.94 Hz, leave a 60 fps stream from the menu and grep logcat for `Set config mode`.
      Must hold: a single switch, to 59.94. On 2026-12-30 every one of nine exits went 59.94, 60,
      59.94, and the last two froze the screen for about 0.6 s each. `Game.onPause()` now withdraws
      the mode request as the activity finishes. Leaving with Home does not finish it until it is
      stopped, so expect that path to be unchanged.

---

## 7. GIP driver defects found against the published spec

Audited against [MS-GIPUSB] v20240916. The wire protocol was sound; these sit above it. **The
first item gates the rumble work in §6** — until now the host was told these pads had no
capabilities at all, so it had no reason to send rumble of either kind.

### The wireless pad now announces itself

`XboxWirelessController` never set `type` or `capabilities`, so the host received
`LI_CTYPE_UNKNOWN` with a zero capability bitfield. Separately, no USB-driver controller ever
set `supportedButtonFlags` — `AbstractXboxController` was assigning its button set to the
live-state field instead — so every one of them also advertised zero buttons.

- [ ] **Rumble arrives at a pad on the wireless adapter at all.** If it already did before this
      change, then the capability was not gating it after all — worth knowing, and worth saying
      so here. If it did not, this is what fixed it, and §6's rumble scaling gets its first real
      exercise.
- [ ] **Trigger rumble arrives** on a pad with impulse triggers. This has almost certainly never
      worked over the adapter, since `LI_CCAP_TRIGGER_RUMBLE` was never advertised.
- [ ] **Wired pads still rumble** — `AbstractXboxController` changed too, so this is the
      regression check.
- [ ] **The host shows the pad as an Xbox controller**, with Xbox glyphs rather than generic ones.
- [ ] **No spurious button press at pairing.** The old code seeded live state with every button
      set, so watch the first moment after a pad connects.

### Battery reaches the host

Battery was parsed natively and thrown away; there was also no callback on `UsbDriverListener`
to carry it. Both are now in place and `LI_CCAP_BATTERY_STATE` is advertised.

- [ ] **Battery level appears host-side** and tracks a real discharge over a session.
- [ ] **Charging is reported while a play-and-charge kit is charging.** The charge state is bits
      5:4 of the status byte (MS-GIPUSB Table 30), decoded now rather than discarded.
- [ ] **A pad with no battery at all**, running off a plain USB cable, reports "not charging"
      with an unknown percentage rather than a wrong number.
- [ ] **The reported percentage tracks reality.** The four levels map to 10/25/50/100, which are
      the spec's own figures rather than invented midpoints — level 01 is defined as
      "approximately 25% charge remaining".
- [ ] **Test on a Series X|S pad specifically.** Those are the ones expected to send the extended
      status message that was previously dropped whole; if battery works there, that fix is
      confirmed too.

### JNI on the input path

The read thread now attaches to the JVM once instead of per input report, and the callback class
and methods are resolved once at registration.

- [ ] **Sustained play on four pads at once** with no dropped, laggy or duplicated input.
- [ ] **No `local reference table overflow` in logcat**, and no crash over a long session. This is
      the specific failure mode if a local reference is left unreleased now that the per-call
      detach no longer frees them. Clear `persist.log.tag` on the Homatics first, and restore `S`
      after.
- [ ] **Pair and unpair repeatedly**, then confirm controllers still arrive and are removed
      cleanly — the attach/detach rework touched those paths too.

---

## 8. GIP metadata (diagnostic)

The driver now reassembles fragmented GIP messages and asks each controller for its metadata.
**Nothing acts on the answer yet** — it is logged so that later decisions can be made from what
the hardware reports rather than from what the driver assumes.

This touches the packet parser every controller input flows through, so the regression checks
matter more than the new output. Fragmented messages take a separate branch and the unfragmented
path is unchanged, but that is the thing to confirm.

**When the request is sent matters as much as what it parses.** The handshake at the top of
`gip.h` puts Identify immediately after the announce, before power mode. Asked later — once the
pad has powered on and started its data classes — the pad answers with its metadata in full and
then stops sending input (`0x20`) and status (`0x03`) for the rest of the connection.

The failure reads as anything but a handshake bug: protocol-control messages keep arriving, so
the guide button still works and the pad still shows as connected, while every stick, button,
trigger and the battery are dead. Confirming a pad connects is therefore not enough — press
something other than the Xbox button.

- [x] **All controller input still works** — buttons, sticks, triggers, guide, rumble. This is the
      regression check, and it caught a real one, though not the parser mistake it was written to
      guard against: the reassembly was correct and the request was simply sent too late.
      *Verified on the NVIDIA Shield TV, Xbox One pad (PID `02dd`) on adapter `045e:02fe`. Input
      reports reaching the driver: 1 in 39 s with the request sent last, 1621 in 53 s with it
      removed entirely, 326 in 38 s with it moved ahead of power mode — the last of those with
      metadata and `Battery: medium, not charging` both arriving as well.*
- [ ] **`Metadata received: N bytes` appears** in logcat shortly after a pad connects, followed by
      one or more `Metadata <element>` lines. Clear `persist.log.tag` on the Homatics first, and
      restore `S` after.
- [ ] **Record the `audio formats` line verbatim** for each pad tested, in the table below. Two
      bytes per entry. This is the specific thing the controller-audio question needs: if a pad
      reports a 48 kHz format, Moonlight's decoded audio would need no resampling to reach it.
- [x] **A cabled pad's USB descriptors are logged**, so whether a given pad has the audio interface
      of MS-GIPUSB 2.2.12 can be answered by plugging it in rather than inferred. Debug builds only,
      logged for every enumerated device including ones the driver declines to claim, from both the
      attach broadcast and the startup enumeration. Note `UsbDriverService` only runs while a stream
      is bound, so plug the pad in and then start a stream, or plug it in while already streaming.
      *Xbox One pad (PID `02dd`, model 1697) cabled to the Homatics Box R 4K Plus: five interfaces,
      with `interface 1 alt 1` carrying isochronous endpoints `0x02`/`0x82` at 228 bytes and 1 ms -
      the audio interface, exactly as specified. Its three interfaces are the three sub-devices of
      Table 1: primary, 3.5 mm audio, other.*
- [ ] **Sanity-check the element parse before trusting anything in that table.** The same Shield
      run reported `Metadata commands: 2 item(s): 17 00`, and a `firmware versions` dump whose
      bytes visibly ran on into the elements printed after it — so the offsets or item widths in
      `IdentifyData` are wrong for at least that pad. Until that is settled an `audio formats`
      line may be reading the wrong bytes entirely, and a 48 kHz answer cannot be believed.

      *Corroborating but not closing, 2026-08-24:* the Elite Series 2 parses cleanly with the
      corrected widths — `Metadata commands: 6 item(s): 20(len 47) 0c(len 17) 09(len 60) 4d(len 64)
      1e(len 64) 0e(len 9)`, plausible lengths throughout, and `firmware versions: 05 00 17 00`
      matching the 5.23 the announce reports. That is a different pad and a different run from the
      one that misparsed, so it does not settle the original complaint.
- [ ] **Two sub-devices answering fragmented metadata at once are reassembled separately.**
      *Never reproduced — the fix is preventive and is not to be recorded as verified.*

      Reassembly was one buffer shared across every device id on a pad, so two fragmented transfers
      in flight together interleaved into it. Nothing reported it: the guard compares the message
      command and both are `CMD_IDENTIFY`, so what came out was one plausible-looking metadata blob
      built from two devices.

      **Neither pad on hand can show it**, and the reason is worth keeping because it explains why
      this survived so long:

      | Pad | Answers the probe on id 1? | Audio metadata |
      |---|---|---|
      | Elite Series 2 `0b00` | yes, fragmented | id 2, **unfragmented** (110 bytes) |
      | Xbox One `02dd` | no — nothing answers the probe | id 3, **fragmented** |

      A pad with both would collide. It was close on the Elite: device 1's transfer completed and
      device 2 announced within the same millisecond.

      To attempt it: debug build, pad powered on with a headset already inserted so its audio
      sub-device is present when `probeSubDevices()` fires, and watch for two chunk streams
      interleaving — `Accessory chunk: #n id=X` with X changing mid-transfer. Strictly sequential
      per id means not reproduced, which is the result so far on both pads.
- [ ] **A sub-device's input is not taken as the pad's.** Debug builds log
      `Ignoring input from sub-device N`. **Expect this to stay silent on both pads** — neither
      declares input (`0x20`) in a sub-device's capabilities — so an empty log is the pass, and a
      line appearing means a pad with a chatpad-like sub-device has turned up and is worth
      recording. The same guard covers the guide button, the serial number and audio samples.
- [ ] **A pad leading with a format other than 48 kHz stereo.** The audio menu now answers from the
      *first* advertised pair, because that is the one 2.2.11 has the host propose. No pad seen
      here leads with anything else — both advertise `09 10` — so the refusal branch is
      unexercised, and it logs `leads with format XX/YY, not 48 kHz stereo` rather than declining
      in silence. If that line ever appears, the question is whether the "first configuration" rule
      is really absolute.
- [ ] **No `Malformed chunk`, `Truncated chunk` or `Chunk overruns` lines** in normal operation.
      Occasional ones during pairing are worth noting rather than ignoring.
- [x] **Accessory clients are reported rather than dropped in silence.** Debug builds log every
      packet addressed to a device id above zero, at the parser's accessory filter, at the
      fragmented-message branch that runs ahead of it, and at the wcid lookup above both. Confirm
      `Accessory diagnostics compiled in` appears once per pad connect first — without it an empty
      result means nothing, since it cannot be told from the diagnostics being compiled out.
      *Xbox One pad (PID `02dd`) on adapter `045e:02fe`, Shield TV: zero accessory packets with the
      headset connected before power-on, zero when hot-plugged mid-stream, and zero across 24 s of
      audio actually being transmitted.*

      **Since explained, and no longer a mystery.** Those zeroes were correct and their cause was
      upstream: [MS-GIPUSB] §2.2.1.4 only enumerates sub-devices after a successful security
      handshake, and this driver had never authenticated. With the handshake implemented (§9) the
      same pad announces `dev=3` within a second of initialising. The diagnostics are still worth
      keeping — they are what proved the absence was real rather than a parser fault, and they are
      how a pad that announces something unexpected would be spotted.
- [ ] **Nothing regresses if metadata never arrives.** A pad that does not answer should still work
      exactly as before — the request failing is logged and otherwise ignored.

| Pad | Firmware | `audio formats` bytes | Notes |
|---|---|---|---|
| Xbox Elite Series 2 `045e:0b00`, device 0 | 5.23.6.0 | *(none declared)* | A pad declares no audio formats of its own and is not supposed to — audio is a separate GIP device with its own metadata |
| its 3.5 mm audio sub-device, id 2, `045e:0b01` | 5.23 | `09 10 09 09` | 48 kHz stereo render (`0x10`) in the first pair, so no resampling. Interface GUID `bc25d1a3-c24e-4992-9dda-ef4f123ef5dc` (IHeadset). Metadata is 110 bytes and arrives **unfragmented** — see section 10 |

---

## 9. GIP security handshake

The driver now performs the [MS-GIPUSB] security exchange when a pad connects. **This is not a
security feature** — the certificate is never validated and the link is still unencrypted. It is
here because §2.2.1.4 makes it the gate on everything else: *"GIP supports enumeration of additional
sub-devices after the primary device has completed the Security Handshake successfully."* No
handshake, no sub-devices, and therefore no headphone audio.

**Both versions are implemented.** v1 (RSA, commands `0x01`–`0x08`) and v2 (ECDH P-256,
`0x21`–`0x27`). The host always opens with a v1 hello; a device that wants v2 answers stating so in
its data header, and the exchange restarts from a fresh transcript. v2 is unauthenticated — the
certificate is requested and hashed in, but its key is never used — and so, in practice, is v1,
where the certificate is never validated either.

**This runs on every pad connect, whether or not audio is wanted**, so the regression checks matter
far more than the feature check. Two connect-loops were inflicted on a real pad while getting the
fragmentation right, so the failure mode is known and unpleasant: the pad cycles connect/disconnect,
its light flashing, with the add/remove device sounds looping.

- [x] **Input works after the handshake.** Buttons, sticks and triggers — not just the guide button,
      which kept working through an earlier regression where everything else was dead (§8).
      *Verified repeatedly on the Shield TV, Xbox One pad (PID `02dd`) on adapter `045e:02fe`.*
- [x] **The pad connects and stays connected**, with no add/remove sound looping and no flashing
      light. *Stable across many sessions after the fragmentation fix.*
- [x] **The exchange completes**, logged as `Security: command 0x…` per message. The sizes to expect
      on a v1 pad, matching the Windows capture:

      | Message | Bytes |
      |---|---|
      | `HOST_HELLO` acknowledged | 6 |
      | `CLIENT_HELLO` | 90 |
      | certificate, reassembled | 825 |

- [x] **A sub-device announces afterwards.** `dev=3` (VID `045e`, PID `02e4`) appears within about a
      second of the pad initialising — the 500–1000 ms §2.2.11 describes. Before the handshake
      existed this never happened under any condition (§8).
- [ ] **A pad that never completes the handshake still works for input.** Pull the batteries mid
      exchange, or test a pad that wants v2. Authentication failing must degrade to "no audio",
      never to "no pad".
- [ ] **Repeated connect/disconnect cycles**, ten or more, with no leak of the per-pad security
      state and no slot exhaustion. Each connect runs a fresh exchange.
- [ ] **Four pads on one adapter** authenticate independently and all four keep working. Each has
      its own sequence pool; a shared counter would show up here and nowhere else.
- [x] **A v2 pad completes the ECDH exchange.** *Verified on the Shield TV, 2026-08-24, with an
      **Xbox Elite Wireless Controller Series 2** (`045e:0b00`, firmware 5.23.6.0, hardware 5.6) on
      adapter `045e:02fe`.* Reproduced across four connects. The pad announces security version 1.0
      in its hello and then asks for v2 anyway, which is why the announce cannot be used to
      discriminate:

      ```
      Security: command 0x22, error 0x00, 90 bytes    ← v1 hello answered with a v2 reply
      Security: device wants protocol v2, restarting the exchange
      Security: command 0x22, 182 bytes
      Security: command 0x23, 778 bytes
      Security: command 0x24, 138 bytes
      Security: command 0x27, 74 bytes
      Security: handshake complete
      ```

      **The request lengths taken from xone's structures were all correct**, which is worth
      recording because they were flagged here as the most likely thing to be wrong. Payload sizes
      answered exactly as predicted; the byte counts logged above are those plus the handshake and
      data headers.

      | Message | Payload predicted | Answered |
      |---|---|---|
      | `CLIENT_HELLO` (0x22) | 172 | 172 |
      | `CLIENT_CERTIFICATE` (0x23) | 768 | 768 |
      | `CLIENT_PUBKEY` (0x24) | 128 | 128 |
      | `CLIENT_FINISH` (0x27) | 64 | 64 |

- [x] **A v1 pad still authenticates with the v2 branch merged.** The upgrade path shares
      `sendAuthPacket` and the version check with v1, so this is the regression that matters more
      than the feature. *Verified on the Shield TV, 2026-08-24, Xbox One pad `045e:02dd` on adapter
      `045e:02fe`, on the same build that completes the v2 exchange.*

      ```
      Device 0 announced, vendor 045e product 02dd
      Security: command 0x02, error 0x00,  90 bytes    ← v1, no upgrade triggered
      Security: command 0x03, error 0x00, 825 bytes
      Security: command 0x08, error 0x00,  74 bytes
      Security: handshake complete
      Device 3 announced, vendor 045e product 02e4
      ```

      Byte counts match the v1 baseline recorded above exactly (90 / 825 / 74), the version check
      never fired, and headphone audio and input both worked on that pad afterwards.
- [x] **The transcript is reset on upgrade.** *Confirmed by implication on the same runs.* If it
      were not, everything would succeed until the final finish messages, which would then
      disagree — and the device accepted `CLIENT_FINISH` rather than stopping there. That remains
      the first place to look for a v2 handshake that reaches `CLIENT_FINISH` and halts.
- [ ] **Timing on a cold boot.** The handshake is sent at the end of `startDevice()`, behind the
      metadata response with a 500 ms fallback. Confirm a pad powered on *before* the adapter, and
      one powered on long after, both authenticate.

Link encryption is deliberately **not** implemented. xone programs a per-client key into the MT76
from the derived session key; the working assumption here was that a pad might withhold audio until
the link was encrypted, and that turned out to be false. `authCompleted()` exists as an unused hook
if it is ever needed. Leaving it out also avoids its failure mode, which is severe: a wrong key
silences the pad completely, input included.

---

## 10. Audio to the controller's headphone jack

Off until switched on from the in-game menu, **Controller headphone audio**, which only appears
when an adapter is running, a pad is paired, and the stream's audio is 48 kHz stereo. Up to two
pads at once; while any pad is on, the TV gets nothing.

**This works**, on two pads now. An Xbox One pad (PID `02dd`) and an **Xbox Elite Series 2**
(PID `0b00`), both over adapter `045e:02fe` on the Shield TV, play the stream's audio through their
headphone jacks, and the TV falls silent while they do. It took the security handshake in §9 to get
there — audio is a sub-device, and sub-devices do not appear until the pad has authenticated.
Details in `app/src/main/jni/xow_driver/AUDIO.md`.

**The Elite took one more fix, and it is the reason to test a second pad at all.** Its audio
sub-device answers metadata in 110 bytes, which fits the Command data class MTU and so arrives
*unfragmented*. `handlePacket()` only dispatched the fragmented form, so the reply was acknowledged
and then dropped, the sub-device was never adopted, and the menu read
`Unavailable (no headset detected)` with the headset plugged in and `Device 2 announced` in the log.
Fragmentation follows size, not message type (2.2.10.4); the two pads sit either side of the MTU
and nothing else about them differs here.

The first two items are the ones that decide whether this ships at all, and **the second is still
open** — the feature works but has not been shown to be worth using.

- [x] **A second pad's audio sub-device is reached**, not just the one the path was built on.
      *Xbox Elite Series 2 on the Shield TV, 2026-08-24.* The full sequence, which matches the
      Windows capture in `AUDIO.md` step for step:

      ```
      Security: handshake complete
      Device 2 announced, vendor 045e product 0b01     ← 3.5 mm audio, spec Table 1's own example
      Metadata from device 2: 94 bytes                 ← 110 on the wire, unfragmented
      Audio device 2 offers 2 format pair(s), first 09/10, announced yes
      Audio: proposed format 09/10 to device 2, awaiting its reply
      Audio: device confirmed format 09/10, starting it
      Audio: device volume, speaker 50% (writable), balance 50, mic 100%, flags 0x84
      Audio: device reported volume, streaming
      ```

      Two things worth carrying forward. The audio device announces on **expansion index 2** while
      carrying PID `0b01`, which [MS-GIPUSB] Table 1 assigns to sub-device *1* of this exact pad —
      so the announced index is what to address, never the PID's implied one. And it announces only
      when a headset is inserted: `probeSubDevices()` at handshake completion finds nothing on
      index 2 until then, which is hot-swap working as §1.2 describes rather than a fault.
- [x] **No pad enabled: nothing changes.** Audio behaves exactly as before, no new logging, and
      the menu entry is the only visible difference. This is what makes the feature safe to have.
      *An empty target list is the normal path and is checked with one volatile read per audio
      frame; the overlay line is likewise absent entirely rather than reading zero.*
- [ ] **Input latency, audio off vs one pad vs two pads.** Audio puts ~192 KB/s per pad onto the
      same 2.4 GHz link the controller input uses. xone gives audio its own hardware queue, which
      *suggests* the radio prioritises input, but that is inference. **If input latency worsens
      measurably, this feature is not worth using** — record the numbers either way. Take them
      from the end-of-stream summary, not the overlay, and compare like with like.
- [x] **Audio is audible in the pad's headphones**, at the right pitch and speed. Wrong pitch
      means the negotiated format and what is being sent disagree.
      *Verified on the Shield TV, Xbox One pad (PID `02dd`) on adapter `045e:02fe`, 4K60 stream.
      Format `09/10`, negotiated from the sub-device's first advertised pair rather than assumed.
      Sender held 125.04 packets/s against an expected 125.00 over 102 s.*
- [ ] **Two pads at once**, both correct. A third shows "Off (two controllers already)" and
      refuses rather than silently doing nothing.
- [x] **A pad keeps its number across a disconnect.** *Verified on the Shield TV, 2026-08-24.*
      Numbering was the adapter slot, and `Mt76::associateClient()` hands out the *lowest free* one
      — so cabling a pad freed slot 1, a second pad took it, and the first came back as 2. Pads are
      now numbered by their wireless address, assigned on first sight and kept for the life of the
      adapter.

      Reached further than the menu label: the number is namespaced into the controller ID, which
      is the key `ControllerHandler` stores a pad's context under, so a returning pad now keeps its
      player number instead of being treated as a new controller.

      To re-test: connect A, connect B, power A off, power A on. A must return to its original
      number rather than taking B's.

      **A pad that leaves for good does not strand its player slot, and this is the question that
      will be asked again.** Three different numbers are in play and only one of them is sticky:

      | Number | Assigned by | Released on removal? |
      |---|---|---|
      | Player number, sent to the host | `ControllerHandler.assignControllerNumberIfNeeded()` | **Yes** — `releaseControllerNumber()` clears the bit, and the next pad to send input takes the lowest free one |
      | This menu's label | `GameMenu.showPadAudioMenu()`, positional | N/A — a departed pad leaves no hole |
      | Pad identity | `XboxWirelessDongle.numberFor()` | **No, deliberately** — releasing it is what would break reconnect stability |
- [x] **A headset pulled from a pad reverts the menu**, rather than leaving it offering `Off` for an
      empty jack. *Verified on the Shield TV, 2026-08-24, both pads, with audio off, with audio on,
      and across a replug.*

      The pad reports it — a Status message addressed to the *audio sub-device*, with Power level
      `00` per Table 30. `statusReceived()` took the device id and never read it, so the report was
      applied to the primary pad. Two symptoms, and the second was never reported because it
      self-corrected:

      ```
      Accessory packet: #5 id=3 cmd=03 ty=2 len=4 size=8
      Battery: absent, running on external power     ← the pad's, and wrong
      Controller is powering off or resetting        ← the pad's, and wrong
      ```

      Those two were pushed to the host as the pad's battery state. **So check battery reporting on
      the host while plugging and unplugging a headset** — it must not flicker to absent. Expect
      `Audio device N reports powering off; forgetting it` and no battery line at all.
- [x] **A headset pulled mid-stream returns audio to the TV** without stalling the stream or
      leaking the sender thread. *Verified on the Shield, 2026-08-24: `Audio session: 535 packets
      sent, 1536 bytes dropped, 0 send failures, 0 underruns` then `Audio disabled for controller`,
      on the teardown thread rather than the driver's read thread.*

      The single dropped buffer is the one in flight when the jack was pulled, and is expected.
      This is a near-rehearsal of the pad-powering-off row below, which is still open — the
      difference is that there the whole pad goes away, not just its audio device.
- [x] **Toggling mid-game** moves audio between the TV and a pad promptly, both directions,
      repeatedly. The toggle runs off the main thread — watch for any UI stall regardless, since
      disabling joins a sender thread that may be inside a USB write with a one-second timeout.
      *Verified both directions across several sessions on the Shield; the TV mutes on enable and
      returns on disable, with no observed stall.*
- [ ] **A pad powering off mid-session** returns audio to the TV, does not silence the stream,
      and does not wedge or leak its sender thread.
- [x] **Input still works on a pad that is streaming audio.** It shares the link and the GIP
      command path with audio, which is much the larger traffic.
      *Verified on every build in this series — buttons, sticks and triggers, not just the guide
      button, per the warning in §8.*
- [ ] **Rumble still works on a pad that is streaming audio.** Not separately checked; input was
      the regression this series kept producing, and rumble was never exercised with audio on.
- [ ] **No pops, clicks or drift over a long session.** Sends are a fixed 1536 bytes and the pad's
      requested flow rate is ignored — and per MS-GIPUSB 3.2.5.1.5 honouring it *is* the mechanism
      that eliminates pops and clicks, so this is the item most likely to fail. If anything is
      heard, that is the fix to reach for.
      *Nothing audible across sessions of up to ~100 s, but that is far short of "long". The
      counters give an objective proxy while listening: 0 dropped and 0 send failures means
      nothing was discarded or refused.*
- [x] **Record what flow rate the pad actually asks for**, in the table below — it was unverified
      for this transport. The spec's examples are per-1 ms USB message (192 bytes for 48 kHz
      stereo) while we send one 8 ms message of 1536, and xone assumes the whole-buffer figure.
      *Answered: **1536**, so the units are whole-buffer and xone's assumption is right. Steady
      throughout, never straying outside the ±32-byte band the device is permitted to modulate
      within.* To see every value rather than only outliers, lower `AUDIO_FLOW_RATE_TOLERANCE` to
      0 in a debug build.
- [x] **The session's health is measurable without a listener.** Four counters — packets sent,
      bytes dropped, packets late by more than 12 ms, send failures — plus the last flow rate, on
      the performance overlay while audio runs and in a summary line when it stops.
      *Reference session: 12816 packets over 102.5 s (125.04/s vs 125.00 expected), 0 dropped,
      0 failed, 179 late (1.4%).* Some lates are structural, not a fault: the host feeds 960 bytes
      every 5 ms and the pad drains 1536 every 8 ms, so the sender's wait alternates 5/10 ms and
      the 10 ms half needs only 2 ms of jitter to cross. **If a stream ever negotiates 10 ms Opus
      frames, expect the late count to rise sharply with no change in audio quality** — four
      packets in five then wait a full 10 ms. Read the count against the frame duration, never on
      its own.

| Pad | Nominal flow rate reported | Range observed | Pops/clicks? |
|---|---|---|---|
| Xbox One, PID `02dd`, adapter `045e:02fe` (Shield TV) | 1536 | no excursions logged | none heard, ~100 s |
- [x] **Headphone volume can be changed from the menu**, and the level shown is the one actually
      in force. Needed because pad audio bypasses AudioTrack and AAudio, so Android's volume and
      the TV remote do not reach it, and a pad with an integrated jack has no volume buttons.
      *Xbox One pad (PID `02dd`) reports `speaker 80% (writable), balance 50, mic 100%, flags
      0x84` — so it comes up at 80, not full scale, and 0x84 is writable plus headset-detected.
      The speaker field being writable means the device does the attenuation itself and the
      software scaling fallback never runs here.*

      The first version of this displayed a nominal 100% before anything had been sent, so
      selecting "100%" raised a volume already shown as 100. **Check the displayed figure against
      the `device volume` log line, not just that the control works.**
- [ ] **A pad that flags its speaker volume read-only** falls back to software scaling. No such
      pad has been seen — this one is writable — so that path is unexercised.
- [ ] **Volume changed on the device itself** is picked up. 3.2.5.1.1 has the device re-send the
      volume message whenever a field changes; nothing here has a device-side control to try it
      with.
- [ ] **A surround stream hides the menu entry** rather than offering something that would send
      6-channel audio to a stereo device.
- [x] **A cabled pad reaches the audio sub-device.** The full GIP stack runs over interface 0's
      interrupt endpoints and the handshake completes, exactly as it does over the adapter.
      *Xbox One pad cabled to the Shield TV, with the wired GIP driver enabled: metadata from
      device 0 (198 bytes), handshake at the same sizes as the wireless exchange and the Windows
      capture (90 / 825 / 74), then `Device 3 announced, vendor 045e product 02e4` with interface
      GUID `bc25d1a3-c24e-4992-9dda-ef4f123ef5dc` (IHeadset) and audio formats `09 10 09 09`.*

      Two things this settled that were open. The pad **answers a metadata request from the Active
      state**, which 3.1.1 says SHOULD NOT happen - so no Set Device State: START is needed to
      wake it. And **it never sends a Hello to us at all**, because Android's driver already took
      it through Arrival; everything has to be started by hand.

      **Do not reset the device to force a Hello.** Set Device State: RESET takes the pad off the
      USB bus - the read fails with `LIBUSB_ERROR_NO_DEVICE`, Android re-attaches it, and the
      permission prompt loops. Seven rounds were inflicted on a real device before this was
      understood. xone's `usb_reset_device()` is the same trap by a different route.
- [x] **A cabled pad's endpoints are read from it, not assumed.** *Both pads verified on the
      Shield TV, 2026-08-24.* An Elite Series 2 could not be driven over USB at all before this and
      took input down with it: every transfer failed `LIBUSB_ERROR_IO` in the same millisecond as
      the open, because the addresses were hardcoded to the Xbox One pad's and the Elite's are one
      higher throughout.

      | Interface | Xbox One `02dd` | Elite Series 2 `0b00` |
      |---|---|---|
      | 0 — GIP | `01`/`81` intr | `02`/`82` intr |
      | 1 alt 1 — audio | `02`/`82` ISOC, 228 both ways | `03`/`83` ISOC, 228 out / **64 in** |
      | 2 alt 1 | `03`/`83` bulk | `04`/`84` bulk |

      Confirm the line `Wired: GIP on 02/82, audio on 03/83 (228/64 bytes)` names the pad in front
      of you. The Elite is the one that matches 2.2.12 — 228 out and 64 in — and `02dd`'s 228 both
      ways is the outlier, so neither pad is the "normal" one to generalise from.

      **The old failure mode is worth recognising**, because it looks like a dead pad rather than a
      driver fault: the claim succeeds, Android's driver has already been detached from interface
      0, and then nothing drives the pad. A device whose interface 0 yields no interrupt pair is now
      refused instead, which releases the interface and lets Android take it back — no headphone
      audio, but input intact.
- [ ] **A pad whose interface 0 has no interrupt pair is refused, and input still works.** The
      refusal path above. Neither pad on hand exercises it, so this is unverified rather than
      passing.
- [x] **Audio reaches a cabled pad's headphones**, over isochronous transfers on interface 1 alt 1.
      *Xbox One pad cabled to the Shield TV: 21900 packets over 87 s - 251.7/s against an expected
      250.0 - with 0 dropped, 0 send failures and **0 underruns**. Volume works too, through the
      same code as the adapter: the pad reports `speaker 80% (writable) ... flags 0x84`, which is
      writable plus headset-detected.*

      **16 ms of queued audio is enough** - four isochronous transfers of four packets, against
      xone's 96 ms. Zero underruns across the session says the tight depth is real rather than
      hopeful. Isochronous reports a status per packet, so raise it only against a measured count,
      never on suspicion.

      Flow rate reads 0 on a cable and that is expected: it arrives on Audio Capture messages,
      which come in on the isochronous IN endpoint that nothing here reads.
- [x] **Enabling and disabling repeatedly stays clean**, without unplugging or restarting.
      **The device is configured once and never renegotiated** - this is the rule to keep. 2.2.11
      has audio flow continually "even if the data represents only silence", and xone configures at
      `gip_headset_probe()` and never again for the life of the client. A per-session
      stop/configure/start cycle degrades the pad a step each time: first session clean, each one
      after it worse, cleared only by unplugging - while our own side measures perfect throughout.
      *If cabled audio ever starts degrading across sessions again, look here first.*
- [!] **A pad left streaming by a killed process plays degraded until the cable is pulled.**
      Understood rather than mysterious, and avoided entirely by exiting cleanly - disable audio,
      or disconnect from the menu, before closing.

      **Part of what was attributed here was ours.** Degraded audio on every session after the
      first had a second cause entirely on the host side - the ring's cushion was built once and
      never rebuilt - and that one is fixed; see the re-priming check below. What remains device-side
      is what was seen *before audio was ever enabled* in a new process: the previous run's stream
      still playing, heard as repeating noise the moment a stream started. Only that part needs the
      cable pulled. Re-test this row after the re-priming fix rather than assuming it is unchanged.

      2.2.11 keeps a started audio device streaming until it is powered off, disconnected or told
      to stop, and Android closes the USB connection before any teardown of ours runs, so the stop
      fails with `NO_DEVICE`. Every recovery available to a *new* process was tried on hardware:

      | Attempt | Result |
      |---|---|
      | Set Device State: STOP on discovery and on teardown | no effect |
      | Set Device State: RESET to the audio sub-device | no effect |
      | Proposing the other advertised format first, so the real one is a change | ran, no effect |
      | Set Device State: RESET to the primary device | pad leaves the USB bus, permission prompt loop |
      | `libusb_reset_device()` re-enumeration, as xone does at probe | pad unclaimed, **input dead**, USB stack cycling |

      **Do not reach for re-enumeration again without reading that last row.** It is what unplugging
      does and what the reference implementation does at every probe, and through a wrapped
      descriptor on Android it is not equivalent - it cost input, which is the product.
      `XboxWiredGipController.resetIfPreviousSessionUnclean()` is kept unused as the record.
- [x] **Streaming is unaffected by cabled pad audio.** Measured from the end-of-stream video
      totals rather than the overlay, which forces GPU composition on this hardware.
      *Two runs on the Shield with a cabled pad taking audio throughout: 2138 frames received /
      2137 rendered, and 4182 / 4182, both with **zero frames lost in zero loss events**, 1 ms
      end-to-end and 0 ms decoder latency. Zero loss is the floor, so an audio-off baseline cannot
      be better - the question is answered without one.*

      The cost that exists is USB and CPU, not frame timing: while a cabled pad has audio
      configured, 1000 isochronous packets a second go out and 1000 come in, with ~500 transfer
      completions and up to 500 event-thread wakeups a second. It runs for the life of the
      connection once audio has been enabled once, because the stream deliberately stays up
      carrying silence. None of it exists with the preference off.
- [!] **Seen once, not reproducible: two controllers reporting audio sessions from one cabled pad,
      with corrupted audio.** One ran clean at 192.3 bytes per packet over isochronous; the other
      discarded 65% of what it was given - 3874176 bytes of 5925120 - with 24 underruns.

      The mechanism is clear even though the cause is not. A controller with no transport sends GIP
      audio down the main link, which on a cable is interface 0's interrupt endpoint: 16 KB/s
      against the 192 KB/s audio needs. So it dropped what it could not send and wrote the rest
      into the same GIP link the isochronous stream was using - two writers, one device.

      Most likely a leftover of the withdrawn re-enumeration path, which built a controller and
      then reset the device out from under it, and of the duplicate-claim guard landing later than
      it should have. Both are now in place and it has not recurred.

      Enabling audio logs the controller's identity and its send path, so a recurrence names itself
      rather than looking like a second pad:
      `Audio enabling on controller 0x…, sub-device 3, transport isochronous|GIP link`.
      Two lines with different pointers is two controllers for one pad; the `GIP link` one is the
      fault.

      *Streaming was unaffected throughout - both measured runs show zero frame loss - so this is
      an audio-path fault only.*
- [ ] **Audio is as good on the second session as on the first.** This is the check for the ring
      re-priming fix, and it is the one that reproduced the fault: enable pad audio, listen,
      disconnect from the menu, reconnect, and enable it again. Before the fix the second session
      and every one after it played gapped and slightly slowed, because disabling audio leaves the
      stream up carrying silence - so the ring drains flat - and re-enabling resumes into the
      running stream without ever rebuilding the cushion. Do three or four sessions in a row: the
      old fault got no worse after the second, it was simply absent from the first and present from
      then on.

      Then do the same across an **app restart**, which is how it was reported.

      Read the session summary rather than trusting your ears alone, since the counters separate
      this from the device-side fault below:

      ```
      Audio session: N packets sent, N bytes queued, N bytes dropped, N late, N send failures,
                     N underruns, last flow rate 192
      ```

      Underruns climbing while bytes dropped stays at zero is a starved ring, which is this.
      Bytes dropped climbing instead is the opposite - the host outrunning the link - and is not.
      A flow rate that sits at 196 rather than moving between 188, 192 and 196 means the device is
      asking for more than a 48 kHz source can supply, which no amount of cushion fixes.

      Expect a few milliseconds of silence at the start of each session, and after any gap: that is
      the cushion being rebuilt, and it is deliberate.
- [x] **The ring collapses after a relaunch and not on a fresh session.** *Measured on the Shield,
      2026-08-19, cabled Xbox One pad.* A fresh session primed once and never again in 60 s, and
      summarised as 56208 packets sent, 128 bytes dropped, 2 late, 0 send failures, 1 underrun,
      flow rate 192 - healthy. The session after a kill-and-relaunch re-primed six times in four
      minutes, 20-80 s apart, on identical host supply. So the ring genuinely runs dry after a
      relaunch, which the old build could not show: priming was a one-shot latch, so a collapse was
      silent and permanent instead of logged and recovered.

      Each `Wired: audio buffer primed, streaming` after the first is one collapse. Counting them is
      now the cheapest read on this fault.
- [x] **It is not the flow rate, and it is not the pad.** *Measured 2026-08-19.* The pad asked for
      192 bytes per millisecond in every session and never once asked for more, dropped nothing and
      failed no sends, and everything queued was drained. What differed was supply: 94% of 48 kHz
      stereo on a healthy session against 23% on the bad one.

      **The host sends no audio at all when the PC is silent** - `Received first audio packet after
      11500 ms` with the PC idle, against `100 ms` with music playing. So a dry ring is normal, and
      the old build's one-shot prime turned the first dry spell into permanent degradation.

      Divide `bytes queued` by the time audio was enabled and compare against 192000 B/s before
      blaming the pad for anything.
- [x] **The announce is the discriminator, and a sub-device RESET cannot restore it.** *Measured
      2026-08-19.* A clean session opens with `Device 3 announced`; a stuttering one goes straight
      to metadata. Five sessions, exact correlation, with 100% supply and no underruns in both -
      so it is device state, not our pipeline. Watch for `announced yes|no` at discovery.

      Resetting the stale sub-device and waiting for the hello §3.1.1 promises was tried on
      hardware: **the pad never announces again**, so the session ends with no audio device at all
      and the menu reports "no headset detected". Reverted. Do not re-try this without a way to
      recover a sub-device that goes silent.
- [!] **Adopting the stale configuration does not cure the stutter.** *Measured 2026-08-19.* The
      mechanism works: `announced no` -> `adopting its configuration` -> volume six milliseconds
      later -> streaming, with no format proposal and no fallback. The two sessions then measure
      identically - 100.0% supplied, ~1000 packets/s, zero dropped, late, failed and underrun, flow
      rate 192 in both - and the adopted one still stutters.

      **Stop looking for a protocol fix.** Every GIP state message has now been tried; the table in
      `AUDIO.md` has all seven. Unplugging the cable is the answer. The change was kept because it
      is what 2.2.11 and xone both describe and it sends strictly less to the device, not because
      it helped - do not read it as a fix.
- [ ] **A relaunched session adopts the pad's configuration instead of rebuilding it.** The check
      for the stutter itself. Unplug first for a clean baseline, then:

      1. Fresh session - expect `announced yes` and the full sequence. Must be no worse than today.
      2. Kill Moonlight, relaunch, reconnect, enable audio - expect `announced no`, **no**
         `proposed format` line, and `adopting its configuration` followed by
         `device reported volume, streaming`.
      3. The summary should still read ~192000 B/s supplied and ~1000 packets/s. It read that while
         stuttering too, so this confirms no regression rather than success - the ears decide.

      If `no volume after 3000 ms; renegotiating the format` appears, the pad did not accept a bare
      START: audio starts three seconds late and behaves as it did before. That is the fallback
      working, not a new fault.
- [ ] **START is repeated until the volume arrives.** 2.2.11 asks for it at 500 ms intervals for up
      to 3 s and it was never implemented, so a lost START left audio enabled and silent. Hard to
      provoke deliberately; the fallback line above is the evidence it runs.
- [ ] **The TV stream is closed while a pad has the audio, not merely silent.**
      ```bash
      adb shell dumpsys media.audio_flinger | awk '/name AudioOut_D,/,/Hal stream/'
      ```
      Expect `Audio moved to a pad; local output closed`, and the stream gone rather than idling.
      Then toggle pad audio off and on **several times mid-stream**: TV audio must come back within
      a buffer or two each time (`Audio returned from the pads; local output reopened`). The rebuild
      is the risk here, not the close - `Unable to reopen local audio output` means it failed, and
      the session stays silent on the TV by design rather than half-open.

      The mediashell `ENCODING_E_AC3_JOC` crash in logcat is a Google bug on audio route changes,
      already present at stream end, and closing the stream will trigger it more often. Not ours.
- [!] **A USB reset does not recover a stale pad, and takes the controller with it.** *Measured
      2026-08-19, and withdrawn.* Retried on a proper footing - detach handling in place and
      verified, permission persisting, the pad re-claimed directly instead of waiting on a broadcast
      that never comes - and it still fails in two distinct ways.

      `USBDEVFS_RESET` does not re-enumerate a device whose descriptors are unchanged: it resets the
      port and restores it in place. So no attach broadcast follows and nothing re-claims the pad on
      its own. Re-claiming it by hand then finds a device that opens, accepts the claim, and answers
      nothing - no metadata, no hello, no input - for as long as it is watched (63 s here), until
      the cable is physically pulled.

      The menu action for it is reverted. It bricked the controller until a replug, which is a worse
      fault than the stutter it was meant to fix. **Do not try a fourth time**; see `AUDIO.md`.
- [!] **Holding the isochronous stream until the volume message did not cure the relaunch
      stutter.** *Measured 2026-08-19.* The gating works as designed - `awaiting the device` at
      enable, `Wired: streaming` only after the volume - and the stale session stutters exactly as
      before. Kept anyway: it matches both references and sends strictly less to a device in a
      state the spec never defines, which is the same standard the adopt change was kept on.
- [x] **The pad's rate adaptation moves - and on a stale pad it thrashes.** *Measured 2026-08-19,
      the first time this fault has been visible from our side:*

      | | Fresh (clean) | Stale (stutters) |
      |---|---|---|
      | Flow range | 188-196 | 188-196 |
      | Changes | 261 / 76 s = **3.4/s** | 693 / 58 s = **12/s** |

      Fresh is textbook drift-dither: one +/-4-byte nudge every ~300 ms, which is what ~50 ppm of
      clock offset needs. Stale is a sustained oscillation at 3.5x that rate for the whole session,
      through delivery our counters score as perfect. The pad's buffer controller is in a limit
      cycle, and the stutter is its fill bouncing off a rail.
- [!] **Halving the isochronous queue did not calm the loop, which settles the mechanism.**
      *Measured 2026-08-19.* At 12 ms of queue the stale session ran 1067 flow changes in 88 s -
      12.1/s, identical to 12.0/s at 24 ms - while the fresh control stayed at 3.85/s. The
      oscillation is completely insensitive to host-side actuation delay: it is internal to the
      pad, its period is the pad's own, and no queue size will fix it. The queue stays at three
      transfers for the 12 ms of pad-audio latency it saves, with delivery measured clean at that
      depth (0-1 underruns per session); it is not a stutter fix and must not be read as one.

      The perceived pitch drop in stale sessions fits the same mechanism: the pad's own buffer
      inserting silence as its controller oscillates is what "audio interleaved with silence
      sounds slowed down" describes, this time on the far side of the cable.
- [x] **The stale-pad rows in the pad audio menu.** *Verified on the Shield, 2026-08-19.* With a
      pad left streaming by a killed process the row carries the replug hint, and reconnecting the
      cable clears it back to plain On/Off. This is the close-out of the whole investigation: the
      fault is the pad's own, unreachable from the host, and the menu turning a mystery stutter
      into an instruction is the fix that ships.
- [ ] **The re-prime recovers a real silence gap.** The check the fix actually needs, and the one
      run 2 did not exercise - it had continuous audio, so the ring never collapsed. Play audio,
      let the PC go **fully silent for a minute**, then play audio again. It must come back clean.
      Each recovery logs one `Wired: audio buffer primed, streaming`.
- [ ] **Whether the flow rate explains it.** The collapse rate implies a supply deficit of roughly
      0.1 bytes per millisecond - about 0.05%, the size of a clock drift rather than a fault. What
      the pad is actually asking for is in the session summary and on the overlay; a rate parked at
      196 rather than moving between 188, 192 and 196 would mean it wants more than a 48 kHz source
      can supply, and no cushion fixes that.
- [ ] **The re-prime does not thrash on a healthy stream.** Untested trade-off, and the risk the
      fix carries. A completely empty ring now costs a full prefill of deliberate silence, where
      before it cost one padded millisecond, so a stream that empties the ring *often* would chop
      rather than merely degrade. It should not happen - the verified sessions report no shortfalls
      at all - but listen across a long session and check underruns are not climbing steadily.
- [ ] **Rate adaptation's effect is unmeasured.** The pad asks for 188, 192 or 196 bytes per
      millisecond in the flow field of its Audio Capture messages, and now gets what it asks for -
      3.2.5.1.5 calls honouring it "the mechanism GIP devices use to eliminate pops and clicks".
      Whether it prevents audible drift over a long session has not been tested.
- [ ] **Two pads at once on a cable**, or one cabled and one wireless together. Never tried.
- [ ] **A pad on a USB cable without the driver enabled is not offered pad audio at all**, rather
      than being offered it and going silent. Confirm the menu entry stays absent when
      *Headphone audio on cabled Xbox pads* is off.

---

## 11. Steam controllers announced as `LI_CTYPE_STEAM`

Valve's vendor ID falls through `sendControllerArrival()`'s vendor switch to
`guessControllerType()`, which now answers `LI_CTYPE_STEAM` for the three Valve gamepad types
SDL's database lists. The type only selects which button glyphs the host draws, so a wrong
answer is cosmetic — but it is cosmetic *on the host*, where nothing in this client's logs
will show it.

- [ ] **A Steam Controller pairs and is playable at all.** More basic than the glyphs, and
      not a given: this client has never been tested against one.
- [ ] **The host draws Steam prompts, not Xbox or generic ones.** Sunshine and GFE both pass
      the type through to the game, so check in a title that shows controller glyphs.
- [ ] **A HORIPAD for Steam is still reported as unknown.** It is deliberately left unmapped —
      Steam-branded, but with no touchpads, gyro or grips — so it should keep whatever the
      host guesses for an unknown pad rather than gaining Steam prompts.

---

## 12. Input path: two-controller checks

Both items below are invisible with a single controller connected — that is the whole reason
they went unnoticed. Each needs a USB-driven pad (Switch Pro, or an Xbox pad on our own
driver) **and** an Android-enumerated pad connected at the same time.

- [ ] **Two pads, both sticks independent.** The scratch vector used for deadzone maths was
      shared across every controller while being written from two threads — the main thread for
      Android-enumerated pads, and the USB driver's reader thread for ours. The symptom is one
      pad's deflection perturbing the other's: hold the left stick hard over on pad A and work
      pad B's sticks, watching for A's reported position twitching. It is now one scratch vector
      per controller, so this should be clean.
- [ ] **Mouse emulation with two pads.** Enable mouse emulation on both and use them together.
      The mouse-emulation maths still shares one vector, which is safe only because that path
      runs entirely on the main thread — this is the check that says so.

---

## 13. USB controller motion is gated on what the host asked for

USB-driven pads used to report gyro and accelerometer on every input report, whether or not the
host had enabled those sensors — the Android sensor path avoids this for free by not registering
a listener until asked, but a USB driver parses motion out of every report it reads. It is now
gated on the rate the host requested.

The failure mode of a wrong gate is **silence, not an error**: motion simply stops reaching the
host, and nothing logs. So these need checking rather than assuming.

- [ ] **Gyro reaches a host that wants it.** With a pad that has one, in a game or test app that
      requests motion, confirm the host receives it. Check Sunshine's log for the enable request
      rather than judging by feel.
- [ ] **Motion stops when the host disables it**, rather than running for the rest of the session.
- [ ] **Motion survives an unplug/replug mid-stream.** This is the one most at risk. A reconnect
      builds a fresh `UsbDeviceContext` with both rates back at 0, so motion depends on the host
      re-enabling it in response to the controller-arrival event. `InputDeviceContext` carries its
      rates across a reconfiguration for exactly this reason; the USB path has no equivalent and
      leans on the protocol instead. If motion does not come back after a replug, that is what to
      fix — carry the rates across, keyed on the controller number.

---

## 14. Overlay composition

**Closed, negative, and reverted.** The overlays were briefly made opaque black (`#FF000000`) on
the theory that their translucent background forced the hardware composer to blend, costing the
video its own plane and making the performance overlay change the frame timing it exists to
measure. Measured on the Shield TV, the theory is wrong twice over. Both overlays are back to
`#80000000`. **Do not retry this** — the reasons it failed are not device-specific bad luck.

### What was measured

Shield TV at 4K, streaming at 4K, release build with the opaque change installed and confirmed
present in the APK (`aapt2 dump xmltree` showed `android:background=#ff000000` on both TextViews).
The comparison apps each set their own refresh rate, so the output mode is given per state below.

```bash
adb shell dumpsys SurfaceFlinger    # the vendor "h/w composer state:" block is the part that matters
```

| State on screen | Output mode | Nvidia HWC 2.0 composition |
|---|---|---|
| Launcher, no video | 4K @ 59.94 | `1 layers in a scratch buffer` |
| Our stream, overlay **off** | 4K @ 60 | `1 layers in a scratch buffer` |
| Our stream, overlay **on** | 4K @ 60 | `2 layers in a scratch buffer` |
| YouTube TV, 4K video | 4K @ 59.94 | `2 layers in a scratch buffer` |
| Kodi, 4K video | 4K @ 23.976 | `3 layers in a scratch buffer` |

In all five, `Compositor: draw_arrays` and every physical display window is idle except the one
holding the scratch buffer:

```
Window 0 (phys 0 caps 1f5): unused
Window 1 (phys 2 caps 1d5): unused
Window 2 (phys 3 caps 0):   unused
Window 3 (phys 1 caps 469 blend 0x100 xform 0x0 z=3): scratch containing N layers
```

### Why it cannot work

**1. A child View's background alpha never reaches the compositor.** Layer opacity comes from the
*window's* pixel format, not from a `TextView`'s background. `Game`'s window has to stay
translucent so the `SurfaceView` can show through it — that is what the layer's
`transparentRegionHint` is for — so the layer stays `blend=PREMULTIPLIED`, `isOpaque=false`,
RGBA_8888 no matter what colour goes in the layout. `#80000000` and `#FF000000` are identical to
the composer. The only lever that would change it, `getWindow().setFormat(PixelFormat.OPAQUE)`,
would black out the stream.

**2. There is no hardware plane to lose.** The Tegra composer puts everything through a scratch
buffer regardless — including Google's own 4K video app, and including the launcher with no video
at all. It is unconditional policy at this display configuration, not something our surface
provokes.

That second point also disposes of the obvious follow-up, that our decoder hands back a buffer the
display windows cannot scan out. Three different Tegra video formats were observed across the
three apps — ours `0x16b`, YouTube's `0x146`, Kodi's `0x18b` — and all three land in the same
scratch buffer. Kodi is the strongest of the comparisons: it drove the display into a 23.976 Hz
mode to match its content and put *three* layers up (video, its 1080p UI window, and a second
720p SurfaceView upscaled to 4K), and still got no plane.

### What this corrects elsewhere

`CLAUDE.md` claimed the overlay "forces GPU composition" on this hardware. It does not — the
composition pass happens with the overlay down, with the app backgrounded, and in other apps. That
sentence has been corrected. The overlay does still perturb what it measures, by adding a second
layer to the pass and by costing the decode thread its formatting work, so *compare overlay-on
with overlay-on* still stands; the reason given for it was wrong.

Our stream is also the leanest of the three on layer count: one layer with the overlay down, where
YouTube pays two permanently and Kodi three.

### Not tested, and deliberately not chased

- [ ] **Homatics Box R 4K.** Its Amlogic composer could behave differently. Left unrun because the
      mechanism in point 1 above is platform-independent — the change could not work there either,
      whatever its composer does with planes.
- [ ] **Whether shallower HDMI signalling frees the display windows.** The link runs
      `Rec.2020, 12-bit YUV422` with `[Dynamically switching Rec.709 on]` in every state above, and
      a shallower mode might let the composer scan out directly. Refresh rate is already ruled out
      — three of them appear in the table (60, 59.94 and 23.976 Hz) and all composite the same way
      — so only the colour depth and colorspace are untested. Not worth chasing: trading output
      quality for one composition pass is a bad deal, and no third-party app gets a plane either.

---

## 15. Copy-free picture data submission

`f8a8ae8a` (#9) stopped routing picture data through a Java `byte[]`. Native now takes the address of
the codec's own input buffer and `memcpy`s the decode unit's buffer list straight into it
(`bridgeDrStartPicData` → `memcpy` → `bridgeDrSubmitPicData`). Parameter sets still take the old
path. The commit shipped explicitly **not validated on hardware**; this section is that validation.

Two things make this different from the other sections here:

- **A clean run proves nothing unless you can show it reached the risky case.** Native writes at
  the buffer's *position*, which is non-zero only when codec-specific data has been prepended for a
  fused IDR frame. IDRs are rare on a healthy stream, so a ten-minute session can easily never test
  the offset arithmetic at all and look identical to one that did. Debug builds therefore report
  `Fused CSD frames`, `Picture data aborts` and `Picture data invariant failures` — **read them, and
  treat a run with `Fused CSD frames: 0` as not having tested anything.**
- **The failure is corrupt video, not a crash**, which on a lossy link is easy to mistake for
  ordinary packet loss. Hence the invariant counter rather than judging by eye.

Debug builds log the whole stream summary at teardown (`Stream summary:` via `LimeLog.warning`),
which is where all of the counters below come from. Release builds do not — the summary is
otherwise only reachable by crashing.

```bash
adb shell setprop persist.log.tag '""'    # Homatics only; restore to S afterwards
adb logcat -d | grep -a -A40 "Stream summary:"
```

### 15.1 Smoke, per device × codec

- [ ] **H.264** streams cleanly for 3 minutes.
- [x] **HEVC** streams cleanly for 3 minutes.
      *Verified on the NVIDIA Shield TV (mdarcy, Android 11) against Sunshine on Windows,
      2026-08-10. 4K60 HDR — `Format: 200` (H265_MAIN10), `OMX.Nvidia.h265.decode`, low-latency on,
      80 Mbps, 415 s, 16172 decode units. `Frames in-out: 16172, 16162`, `Frame losses: 0 in 0 loss
      events`, RTP `136220` packets with 0 failed/OOS/invalid/decrypt-failed,
      `Picture data invariant failures: 0`, `Picture data aborts: 0`, no native bailouts.*
- [ ] **AV1** streams cleanly for 3 minutes. Distinct risk class: AV1 has no separate parameter set
      NALUs, so *all* of its bytes take the new path and the sequence header rides inside the
      picture data. Confirm `CSD stats: 0, 0, 0` — a non-zero value there means the fused branch is
      prepending on AV1 and the offset risk applies to it too.
      *Not testable on the Shield: the summary reports `AV1 Decoder: (none)`. Covered on the
      Homatics instead — see below.*

> **AV1 partially verified on the Homatics, 2026-08-11, release build.** `c2.amlogic.av1.decoder`
> (hardware), `video/av01`, 1920x1080, **45020 frames over 750 s**, ending `error_state: STARTED`
> with no error code. Neither native bail-out appeared (`Codec input buffer is not direct`,
> `exceeds input buffer capacity` — these are `__android_log_print` in `callbacks.c` and are *not*
> stripped from release, which is what makes this checkable without a debug build). No dropbox
> crash. The stream took genuine packet loss during the run — 25 `Invalidate reference frame`
> requests — and kept decoding.
>
> This matters because AV1 is the codec where **every byte takes the new path**: no separate
> parameter set NALUs, so `submitCsdBeforePicData` returns `CSD_NOT_NEEDED` and the sequence header
> rides inside the picture data.
>
> **Still outstanding for AV1:** the byte-level invariant counters, which need the instrumented
> debug build. Note the offset risk does *not* apply here — with no CSD to prepend the write offset
> is always 0 — so what the counters would add is confirmation of length and of a valid OBU header
> at the write offset, not the fused-offset case.
>
> **Getting AV1 at all needs a host that can encode it.** An earlier attempt silently negotiated
> H.264; confirm with `dumpsys media.metrics`, which records the codec on *release*, so stop the
> stream before checking. Release builds strip `LimeLog.info`, so logcat will not name the codec.
- [x] `Frames in-out: N, M` — the gap stays small and constant. A **growing** gap means frames enter
      the codec and never come out, which is the signature of a wrongly-offset write.
      *Shield/HEVC: gap of 10, flat across 16172 frames.*
- [x] `Picture data invariant failures: 0` on every run. *Shield/HEVC: 0.*
- [x] These two native errors never appear — either is a hard fail:
      ```bash
      adb logcat -d | grep -a -E "Codec input buffer is not direct|exceeds input buffer capacity"
      ```
      *Shield/HEVC: neither appeared.*

> **The 2026-08-10 Shield run passed everything above and still tested nothing that matters.**
> `Fused CSD frames: 0` and `CSD stats: 1, 1, 1` — one VPS, one SPS, one PPS, so **exactly one IDR
> in 415 seconds**. That IDR took the `CSD_SUBMITTED` branch and wrote at position 0, meaning the
> non-zero-offset arithmetic ran zero times out of 16172 decode units. Without those counters the
> run reads as a full pass. This is the case 15.2 exists for, and on a clean link it is the *normal*
> outcome, not an unlucky one.

### 15.2 Forced IDRs — the offset case

`fusedIdrFrame` is `FEATURE_AdaptivePlayback`, which both target decoders report, so every IDR
*after the first since the last codec configure* prepends CSD and hands native a non-zero position.
Note the "since the last configure": `configureAndStartDecoder()` resets `submittedCsd`, so each
codec recovery restarts that sequence and you need two IDRs after one before the fused path fires.

Force IDRs with packet loss. It has to be applied on the **host**, not the device — these boxes have
no `tc` and are not rooted. The host is Windows, so there is no `netem`; use
[clumsy](https://jagt.github.io/clumsy/) (WinDivert-based, needs Administrator):

```
Filter:  outbound and udp and (udp.SrcPort == 47998 or udp.DstPort == 47998)
Drop:    checked, Chance 3%
```

47998 is the video stream's UDP port (`RtspConnection.c:1278`); scoping the filter to it keeps the
loss off RTSP and control, so the session degrades the way real packet loss does instead of
collapsing. 3% forces several IDRs a minute while staying watchable — 1% is a slow drip, 5%
saturates.

**Confirm the shaper is actually doing something** before trusting a clean result: `Frame losses: N
in M loss events` must be climbing in the summary. A filter that matches nothing looks exactly like
a passing test.

If installing a kernel-mode driver on the host is not acceptable, these produce IDRs with no extra
software — fewer at a time, so they suit 15.1 rather than the ≥30 this section wants:

- Alt-Tab away from the game and back
- Toggle the game between fullscreen and windowed
- Change the host's resolution or refresh rate
- Win+Alt+B (HDR toggle) — this one also forces a codec restart, see 15.3

- [x] ≥30 IDRs in the run (`grep -c "IDR frame request sent"`), with `Fused CSD frames` climbing
      alongside `Frame losses: N in M loss events`.
      *Shield/HEVC 4K60 HDR, 2026-08-10: 8 IDRs carrying CSD, of which **6 took the fused branch**.
      Fewer than 30, but the offset case is now genuinely covered rather than assumed — see the
      consistency check below.*
- [x] `Picture data invariant failures: 0`.
      *0 across 21893 decode units including all 6 fused writes. Each was checked for correct
      length, correct start offset, and a valid Annex-B start code at the write offset.*
- [ ] No corruption at IDR boundaries **that a baseline build does not also show under the same
      loss** — run `HEAD~1` at the same clumsy drop chance as the control, because packet loss
      produces its own artifacts.
- [ ] Repeat on H.264 **and** HEVC: HEVC adds a VPS, so the prepended CSD length differs and so
      does every offset derived from it. *HEVC done; H.264 outstanding.*

> **What actually worked, 2026-08-10.** Not packet loss. A **host-side refresh-rate change**
> reinitialised the Sunshine encoder and produced a run of IDRs *without* restarting the client's
> codec, which is the only condition that reaches the fused branch. The host game fell over doing
> it; the client did not, and that is what generated the 3 loss events.
>
> **Do not use the HDR toggle for this.** It restarts the codec, and `configureAndStartDecoder()`
> resets `submittedCsd` (line 663), so the IDR that follows a restart always takes the
> `CSD_SUBMITTED` branch at position 0. Each toggle supplies one IDR *and* resets the flag that
> would have made the next one fused, so twenty toggles yield twenty IDRs at position 0 and
> `Fused CSD frames: 0`. The toggle is for 15.3; it is actively counterproductive here.
>
> **The counters cross-check each other**, which is worth knowing when reading a future run:
> `CSD stats` counts IDRs that carried parameter sets, and every such IDR either prepends or does
> not. This run: 8 IDRs = 2 at position 0 (stream start, plus one after the single codec restart)
> + 6 fused. If those do not add up, either the model or the instrumentation is wrong.

If RFI is soaking up the losses (`Invalidate reference frame request sent` instead of `IDR frame
request sent`), switch to a codec where `refFrameInvalidationActive` is false, or the run will not
produce the IDRs this test depends on.

**On the Shield that escape hatch does not exist.** Measured 2026-08-10: RFI is active for *both*
codecs there —

```
Decoder OMX.Nvidia.h264.decode will use reference frame invalidation for AVC
Enabling HEVC RFI based on low latency option support
Decoder OMX.Nvidia.h265.decode will use reference frame invalidation for HEVC
```

so packet loss is recovered by invalidating reference frames rather than by a full IDR, and adding
loss will not reliably produce the IDRs this section needs. The summary confirms it end to end:
`RFI active: true`, `Fused IDR frames: true`, and one IDR across a 415 s stream.

That leaves the **host-side encoder triggers** listed above — resolution or refresh-rate change,
fullscreen toggle, Alt-Tab — as the route that works. They produce genuine IDRs without going
through loss recovery *and* without restarting the client's codec, which is the combination the
fused branch requires. A refresh-rate change is the one confirmed to work on 2026-08-10.

### 15.3 Codec recovery — the memory-safety window

Between `bridgeDrStartPicData` returning and `bridgeDrSubmitPicData`, native holds a raw pointer
into a codec input buffer. The commit argues recovery cannot free it underneath, because the
quiesce barrier is only reached from `fetchNextInputBuffer()` and `queueNextInputBuffer()`, one on
each side of the window. **That is an argument, not a test.**

There is a free detector for it: `doCodecRecoveryIfRequired()` sets `nextInputBuffer = null`, and
`submitPicData()` dereferences it without a guard, deliberately. So the failure is a
`NullPointerException` naming `submitPicData` rather than silent memory corruption.

The repeatable provocation is `setHdrMode()`, which promotes to a full codec restart on every HDR
metadata change and resets the attempt counter, so it never exhausts its retries. Toggle HDR on the
Windows host with **Win+Alt+B** (or Settings → System → Display → Use HDR) ~20 times during a
stream.

The argument covers our own recovery and nothing else. A codec that fails by itself can release its
buffers without waiting for the barrier, and `fetchNextInputBuffer()` used to hand out the buffer it
had fetched a frame earlier without looking. Since section 45 it checks for a pending recovery first,
which leaves only the time native spends copying one frame. A failure there is not a
`NullPointerException` but a native crash with `BridgeDrSubmitDecodeUnit` or `memcpy` on the stack.

Preconditions, all of which silently produce zero recoveries if missed — check the log line, not
the intent: HDR must be enabled in Moonlight's stream settings, the host display must be
HDR-capable, and the client must have negotiated an HDR-capable codec (HEVC Main10 or AV1, not
H.264). Confirm `Codec recovery attempt: 1` appears after the first toggle before doing the other
nineteen.

- [ ] ≥20 `Codec recovery attempt: N` lines, stream recovers each time.
      *Only 1 so far (Shield 2026-08-10). The quiesce barrier engaged as designed —
      `Waiting to quiesce decoder threads: 6` then `Codec recovery attempt: 1` then
      `Trying to restart decoder after CodecException` — and the stream recovered. One cycle is
      not twenty; this box stays open.*
- [ ] **No** `NullPointerException ... at ...MediaCodecDecoderRenderer.submitPicData`. This is the
      one signature that falsifies the commit's memory-safety argument outright.
      *None in that single cycle. Open until there are enough cycles to mean something.*
- [ ] Nothing in the dropbox (`logcat -b crash` is always empty on the Homatics):
      ```bash
      adb shell dumpsys dropbox --print data_app_crash
      ```
- [ ] **Two HDR changes close together.** Toggle HDR off and on again as fast as the host allows,
      ~20 times. The picture must keep moving and end in the right mode. A second change used to be
      lost if it arrived during the restart, and could freeze the video for good if it arrived just
      as the restart finished, with `Waiting to quiesce decoder threads` repeating every second.
      Both came from reading the code and a model of it, never from a box.
- [ ] Run HDR toggling **and** 3% loss together for 10 minutes. The interaction is where a stale
      offset hides: recovery resets `submittedCsd`, so the next IDR writes at 0 and the one after
      writes at the CSD length.

### 15.4 Abort and buffer reuse

`abortPicData()` clears the retained buffer; `fetchNextInputBuffer()` short-circuits while it is
non-null. If the clear were missed, a retried fused IDR would prepend CSD twice and shift every
subsequent write by a constant.

- [x] `Picture data aborts` is **non-zero** — otherwise this path was never exercised and the box
      below is not a pass. Aborts occur during recovery quiesce, so 15.3 is the way to provoke them.
      *Shield 2026-08-10: 1 abort, during the codec restart from the HDR toggle.*
- [x] `Picture data invariant failures: 0` across a run containing aborts.
      *0. The fused IDRs that followed the abort did not double-prepend CSD — that failure would
      have shifted every subsequent write by the CSD length and lit this counter up.*

### 15.5 CheckJNI

The commit adds a new JNI protocol: an object reference held across a call, `GetDirectBufferAddress`
/`GetDirectBufferCapacity`, a `DeleteLocalRef` and three new upcalls. CheckJNI validates all of it.

```bash
adb shell setprop debug.checkjni 1
adb shell am force-stop com.limelight.debug
# relaunch, stream 10 minutes with forced IDRs and one recovery
adb logcat -d | grep -iE "checkjni|JNI ERROR|JNI WARNING"
adb shell setprop debug.checkjni 0
```

- [x] `Late-enabling -Xcheck:jni` appears — **without this line CheckJNI was not on** and the run
      proves nothing.
      *Confirmed on the Shield 2026-08-10: `limelight.debu: Late-enabling -Xcheck:jni`. Note the
      tag is the truncated process name, not the package — grep for `Late-enabling`, not for
      `limelight`.*
- [x] No JNI errors naming `bridgeDrStartPicData`, `bridgeDrSubmitPicData`, `bridgeDrAbortPicData`,
      `GetDirectBufferAddress` or `java/nio/Buffer.position`.
      *Shield 2026-08-10, `debug.checkjni 1` confirmed engaged: clean across two streams totalling
      ~38k decode units, 1 codec restart and 1 abort — so all three new upcalls were exercised, not
      just the two on the steady-state path.* Compare any complaint against a
      `HEAD~1` build before treating it as new — the `DetachCurrentThread`-with-pending-exception
      pattern predates this commit.

### 15.6 Performance — what is and is not measurable

The change removes one `memcpy` of an average 20–40 KB frame: roughly **10–25 µs per frame, ~0.1% of
one core at 60 fps**.

**This is not observable as latency and must not be reported as such.** `getAverageEndToEndLatency()`
is integer milliseconds; the change is a rounding error within it. `getAverageDecoderLatency()`
returns 0 unless the build is debug *and* the overlay is visible.

Measure the CPU cost on the submitting thread instead. That thread is **`VideoRecv`** on the Shield
and was on the Homatics when this was measured. Since section 45 the Homatics' decoders no longer
have `CAPABILITY_DIRECT_SUBMIT`, so there moonlight-common-c creates `VideoDec` and submits from it.

```bash
PID=$(adb shell pidof com.limelight.debug | tr -d '\r')
adb shell "grep -H . /proc/$PID/task/*/comm" | grep -i VideoRecv
adb shell "cat /proc/$PID/task/<TID>/schedstat"   # field 1 = sum_exec_runtime, ns
```

- [ ] `simpleperf` shows the `SetByteArrayRegion` frame beneath `BridgeDrSubmitDecodeUnit` present
      in a `HEAD~1` profile and **absent** at `HEAD`. A frame disappearing is unambiguous in a way a
      sub-percent timing delta is not; this is the primary evidence.
      *Not run yet. Release builds were not `profileable` when this was written, so simpleperf
      refused them, and debug builds are useless for this because ART forces CheckJNI on for any
      debuggable app — see below. The manifest now declares `<profileable android:shell="true"/>`;
      the `HEAD~1` side still needs a rebuild with that line added.*
- [x] Paired `schedstat` runs (5 per build, alternating, fixed 300 s, fixed scene, overlay state
      identical) report a mean and a spread. **If the spread swallows the difference, say exactly
      that** — per CLAUDE.md, a metric that can be wrong is worse than no metric.
      *Done 2026-08-11, Shield, release builds, 120 s paired windows, 4K60 HEVC, overlay off.*

**Result: no measurable difference, in either direction.** Six 90-120 s windows on the Shield,
release builds either side of the change, alternating between them, 4K60 HEVC over wired Ethernet,
overlay off. Normalising submit-thread CPU by bytes received:

| | baseline | HEAD |
|---|---|---|
| mean | 9.81 ns/byte | 9.96 ns/byte |
| sd | 0.35 | 0.58 |
| range | 9.56 - 10.21 | 9.33 - 10.47 |

Difference in means +1.5%, t = 0.38 against ~2.8 needed for significance at this sample size. The
best-matched pair, where bytes received agreed to 0.1% (794/787 MB vs 793/787 MB), differs by
**-0.4%**. The 95% interval on the difference spans roughly -10% to +12%, so the honest claim is
**"no effect larger than about 10% either way on that thread"**, not "no effect".

**A single unpaired comparison suggested a 4-5% regression and it was noise.** That pair had HEAD
measured before baseline and content that differed by 1.5% in bytes, and it landed inside the
baseline's own later spread. One run per build is not enough here whatever it appears to show;
alternate the builds and normalise, or do not draw the conclusion.

**Normalise by bytes received, not by the codec threads.** `submit/codec` swung from 0.58 to 1.31
across sessions purely on content, because codec CPU tracks frames while the submit thread tracks
bytes. It is only meaningful within a single session. Bytes come from `/proc/net/dev` on the
interface carrying the stream, sampled either side of the window.

**Content intensity dominates everything and must be reported.** Between sessions here the stream
ranged from 34 to 70 Mbps and submit-thread CPU from 7.9 to 90 ms/s - an order of magnitude - while
the effect under test is a few percent. Static content is worst: it minimises frame size, which is
exactly what the removed copy scales with, so the first attempt at this measured a regime where the
change cannot matter. Use sustained high-motion content and record the Mbps alongside any result.

**What this means for the change.** It is a null result on CPU, not evidence against the change.
The second copy is provably gone from the code and the correctness work stands; what the numbers say
is that at realistic frame sizes the saving does not clear the measurement noise on this hardware,
so the commit should be described as structural rather than as a measurable CPU win. Note also that
the change trades one bulk copy for several JNI operations per frame - two upcalls plus
`GetDirectBufferAddress`, `GetDirectBufferCapacity` and a `position()` call - which plausibly offsets
some of the saving and is consistent with measuring nothing.

**On the Homatics the change is real: about 6% off the submit thread, reproduced twice.**
H.264 at 4K, release builds, alternating, two 90 s windows each, normalised by bytes received on
`wlan0`:

| bitrate | baseline | HEAD | delta |
|---|---|---|---|
| 82 Mbps | 10.26 ns/byte | 9.65 ns/byte | **-15.0%** |
| 152 Mbps | 8.92 ns/byte | 8.40 ns/byte | **-5.9%** |

Two independent pairs at different operating points agreeing to 0.1 points is much harder to explain
as noise than any single pair. It is also specific to the thread the change touches: across the
152 Mbps pair every other thread came in at **+0.8%** per byte, with the largest controls flat
(`MediaCodec_loop` -0.6%, `CodecLooper` -1.0%). In absolute terms the submit thread went from
170 to 160 ms/s at 152 Mbps, roughly 1% of one core.

**So the answer is device-dependent, and that is the finding.** No effect on the Shield (Tegra X1,
strong memory subsystem, effect below a ±10% resolution), a repeatable ~6% on the Homatics
(32-bit userspace on Amlogic S905X4). The copy costs real time on the weaker memory subsystem and
vanishes into the noise on the stronger one. Measuring only the Shield would have concluded the
change was worthless; measuring only the Homatics would have overstated it.

**Match the bitrate before comparing.** Per-byte cost is not scale-invariant - it fell from ~10.3 to
~8.9 ns/byte on the same build purely by going from 81 to 152 Mbps, as fixed per-frame overheads
amortise over more bytes. Only compare runs at similar Mbps, and record the Mbps with every result.

**Codec coverage on the Homatics.** All of the above is **H.264**. HEVC is reported broken on this
box, and AV1 could not be exercised: the box has `c2.amlogic.av1.decoder` in hardware, but the
Sunshine host could not encode AV1, so the client silently negotiated H.264 - confirmed by
`dumpsys media.metrics` showing `c2.amlogic.avc.decoder` instantiated and no `av01` instance. AV1
therefore remains the one untested risk class, and it is the one where **100% of bytes take the new
path**. It needs a host with an AV1-capable encoder.

**Identifying the submit thread: do not grep for `VideoRecv`.** It does not exist at runtime.
`callbacks.c:98` calls `AttachCurrentThread(JVM, &env, NULL)` with no `JavaVMAttachArgs`, so ART
assigns a default name *and renames the OS thread* on its first JNI call. It appears as an anonymous
`Thread-N` (`Thread-46` and `Thread-14` in the two runs here). Identify it by position instead: it
is the anonymous `Thread-N` whose TID falls between `Video - Rendere` and `VideoPing`, matching the
creation order in `VideoStream.c`. On the Homatics there are two such threads since section 45: the
first receives and the second, created right after it, submits. Only the second calls into Java, so
the first keeps the name `VideoRecv`.

```bash
PID=$(adb shell pidof com.limelight.unofficial | tr -d '\r')
adb shell "for t in /proc/$PID/task/*; do printf '%s %s %s\n' \$(basename \$t) \
  \"\$(cat \$t/comm)\" \$(cut -d' ' -f1 \$t/schedstat); done"
```

`schedstat` field 1 is `sum_exec_runtime` in ns and is readable from a plain `adb shell` even for a
non-debuggable release build, which made it the only performance method available here before the
manifest declared `profileable`.

### 15.7 Known gaps

- **ASan would not catch an overrun of the destination.** MediaCodec input buffers are allocated by
  the codec service and mapped in; they carry no ASan redzone, so a write past the end lands in
  adjacent mapped pages silently. ASan does still cover over-reads of the source `LENTRY` buffers,
  which are `malloc`'d by the depacketizer. Worth knowing before spending a day on it — 15.3's NPE
  detector and 15.5 cover the actual hazard better.
- **HWASan is unavailable on both devices.** It needs arm64 plus Android 14 or a HWASan system
  image: the Shield is arm64 but API 30 on a stock image, the Homatics is Android 14 but 32-bit.

---

## 16. Loss recovery (upstream `62e0663`, atomics and intra refresh)

All of these need deliberate packet loss to mean anything. Stream over Wi-Fi at a distance, or
shape the link — the point is to force the FEC queue to give up on whole frames, not merely
to drop the odd packet.

### Loss without RFI (upstream `62e0663`, which retired patch 0003)

This only matters on a client streaming **without** reference frame invalidation, which
means an **Amlogic box** — the Shield TV keeps RFI and never takes it. Confirm which side you
are on first: absence of `will use reference frame invalidation for HEVC` in logcat for the
chosen decoder is the check.

Patch 0003 armed the keyframe request after every FEC-reported loss. Upstream's fix is
narrower and better: the FEC queue no longer *predicts* a loss when it cannot issue an RFI,
so a frame whose last packets were merely late is now completed rather than abandoned. A
frame that really is lost still requests a keyframe on the next fully received frame,
through the depacketizer's own frame-gap check — that path was never the broken one; the
freeze was specifically a predicted loss that then arrived complete, leaving no gap to
detect.

- [ ] **`Sending speculative RFI request for predicted loss` never appears.** That line is
      the prediction firing; without RFI it is now unreachable, and seeing it means the
      submodule is behind `62e0663`.
- [ ] **`Reached consecutive drop limit` stops appearing** on ordinary loss. That line was
      the old recovery mechanism firing, 120 frames after the loss; seeing it now means the
      fix is not doing its job. This is the single most diagnostic line.
- [ ] **Recovery is roughly a frame interval plus a round trip**, not the 2 s at 60 FPS / 4 s
      at 30 FPS it was. Time it against a moving scene rather than a menu.
- [ ] **`Network dropped 1 frame` is followed by `Waiting for IDR frame` and a recovered
      picture**, rather than the wait repeating while the video stays frozen.
- [ ] **Fewer frames are lost for the same packet loss than the build that carried 0003.**
      Every prediction used to cost the frame even when it would have completed. The
      end-of-stream `Frame losses: N in M loss events` line is the number to compare, on the
      same link and the same scene.
- [ ] **Fire TV Cube keeps its fast path.** `Enabling HEVC RFI on confirmed-safe Amlogic
      device` must still appear, since that device is the exception to the Amlogic rule and
      therefore keeps speculating, as the Shield does.

### Loss with RFI (upstream `d85371c`)

The **Shield TV** side of the same bump. When a frame spans several FEC blocks — 4K IDR
frames routinely do — and one block is lost, the queue used to report the loss against the
frame number it was *expecting* rather than the one it *received*, and then suppressed the
report for the following frame if that was lost too.

- [ ] **`Sending RFI request for unrecoverable frame N` names the frame that was actually
      lost.** Cross-check `N` against the surrounding `Network dropped` lines: they should
      agree, where before they could be one apart after a multi-block loss.
- [ ] **Two consecutive lost frames produce two RFI lines**, not one. The second was the
      suppressed case.
- [ ] **No regression otherwise.** Single-block losses should behave exactly as before.

### Dropping a partially received IDR frame (upstream `be43885`)

Both devices. Loss that lands *inside* an IDR frame — which is likely, since it is the
largest frame and follows a request the network was already struggling under — used to drop
the frame state without insisting on a fresh keyframe, so an RFI client could resume on
P-frames referencing a keyframe it never fully had.

- [ ] **A loss during a keyframe is followed by `Waiting for IDR frame`**, even on the Shield
      where RFI would otherwise be preferred.
- [ ] **No smear or grey blocks that persist across several seconds** after a loss burst
      that hit a keyframe. Persistent corruption that clears only on the next periodic
      keyframe is the symptom this fixes.

### Atomics (patch 0004, now upstream)

Patch 0004 was dropped at the `bf0fe07` bump (§34): upstream's own C11 atomics cover the same two
variables (`b0deb0a`, `7fd0f25`) and several more. The checks are unchanged, but they now test
upstream's memory orderings rather than ours. No behaviour change is expected; this is a
regression check on the teardown path, which runs on every connection.

- [ ] **Connect and disconnect ten times in a row** without a hang or crash.
- [ ] **Background the app mid-stream** (Home, or a PiP transition) and return. `onStop()` is
      one of three entry points into the interrupt path and fires on ordinary backgrounding.
- [ ] **Disconnect during the handshake**, before the stream starts — this is the case where
      `interruptConnection()` races a `startConnection()` that holds the monitor.
- [ ] Verify on **armeabi-v7a**, not only arm64. 32-bit codegen is where this would show.

### Intra refresh (patch 0005, now upstream)

Patch 0005 was dropped at the `bf0fe07` bump (§34): upstream merged the same change as `0d92c94`,
same `0x80` capability bit and the same SDP attribute, so `MoonBridge.CAPABILITY_INTRA_REFRESH`
did not change. Needs **Sunshine on an NVIDIA GPU**; AMD and Intel hosts parse the attribute and ignore it.

- [ ] **Default off is unchanged.** With the setting off, the stream behaves exactly as
      before. This is the one that matters — the feature is opt-in precisely so the default
      path stays untouched.
- [ ] **Toggling it on starts a stream at all**, and the host log shows intra refresh enabled.
- [ ] **Watch static and low-complexity scenes** — menus, pause screens, a stationary camera —
      for shimmer or creeping corruption. This is the known failure mode reported by the Xbox
      client, and the reason the setting is experimental.
- [ ] **Recovery after loss is smoother**, without the bitrate spike and visible hitch a
      keyframe produces. If it is not, the feature is not earning the risk.
- [ ] **An AMD or Intel Sunshine host still streams normally** with the setting on.

---

## 17. Fractional refresh rates under "cap FPS" pacing

The client used to request `roundedRefreshRate - 1` whenever cap-FPS pacing met a display at or
below the requested rate — 59 fps on a 59.94 Hz panel. It also sent the panel's exact rate as
`clientRefreshRateX100`, which Sunshine can turn into a precise 30000/1001 encode. It never got
the chance: Sunshine discards that value when it differs from the requested rate by more than 1%
(`src/rtsp.cpp`), and 59.94 against 59 is 1.6% out. The host fell back to integer 59 every time.

The client now asks for 60 on such a display and lets the exact rate through the guard, so the
stream should land on 59.94 rather than a whole frame below it.

**Take the numbers from the end-of-stream summary, not the overlay.** The overlay still perturbs
what it measures — it adds a layer to the composition pass and its formatting costs the decode
thread — so compare overlay-on with overlay-on. It does *not* force GPU composition; see §14.

### 17.1 Fractional rates below 50 Hz never reach this branch

Found by `FramePacingSelectorTest`, not on hardware, and **deliberately not fixed** — which of the
two behaviours is right depends on how a 24p display actually behaves.

`FramePacingSelector.select()` rejects a rounded rate of 49 Hz or below as bogus and downgrades
pacing to balanced *before* it tests for a fractional rate. 29.97 and 23.976 round to 30 and 24, so
both are caught by that check and can never reach the fractional branch — even though the epsilon's
own comment names them as the modes it exists to separate. Only 59.94 (and any other fractional
rate above 49 Hz) gets there.

So on a 23.976 Hz output — a real mode both boxes expose for 24p film content — asking for cap-FPS
pacing silently yields balanced pacing and the requested rate, not a 24 fps request carrying the
exact rate. The test suite pins the behaviour as it stands rather than the behaviour the comment
implies, so whichever way this is settled, the change will be visible.

The open question is whether the `<= 49` rejection is meant to catch genuinely bogus reports (0 Hz,
1 Hz — a display that has not settled) or is meant to exclude low modes from capping on purpose. If
it is the former, the fractional test belongs before it. Reordering blind would change what every
24p and 30p stream requests from the host, which is why it is recorded here instead.

- [ ] **Set a box to a 23.976 or 29.97 Hz output mode** and confirm the client logs
      `Bogus refresh rate: 24` (or `30`) rather than `Fractional display rate ...`.
- [ ] **Stream 24 fps content with pacing set to "cap FPS"** and record `globalVideoStats`.
- [ ] **Decide from the drop/duplicate counts** whether the stream is worse for having been
      downgraded to balanced. If it is, move the fractional test above the `<= 49` rejection and
      narrow that rejection to the rates that are actually implausible.

- [ ] **Set each box to a 59.94 Hz output mode** and confirm the client logs
      `Fractional display rate 59.94; requesting 60`. If it logs nothing, the display is reporting
      a whole 60.000 and this section cannot be tested on it — record that and move on.
- [ ] **Stream at 60 fps with frame pacing set to "cap FPS"** for several minutes of steady
      motion, and record from `globalVideoStats`: frames received, frames rendered, and the
      dropped/discarded counts.
- [ ] **Compare against the same run on the previous build.** The pass condition is that the slow
      periodic drop or duplicate — roughly one per 17 seconds at 59 fps against 59.94 Hz — is gone,
      with no new stutter in its place.
- [ ] **The Sunshine host log retains the rate.** It should not log the value being discarded, and
      the encoder should report 59.94 rather than 59.
- [ ] **A whole-number display is unchanged.** At a true 60.000 Hz the client must still request
      59 — that path is deliberately untouched, and it is the one that protects against queueing.
- [ ] **A non-Sunshine host still behaves.** This is the risk case: if the host ignores
      `clientRefreshRateX100`, the client is now asking for 60 on a 59.94 Hz panel, which is
      exactly the over-rate condition cap-FPS pacing exists to avoid.

Reading `LimeLog` output on the Homatics needs `adb shell setprop persist.log.tag '""'` first, and
`adb shell setprop persist.log.tag S` afterwards to restore the shipped value.

---

## 18. Client unique ID

The `uniqueid` query parameter rides on **every** HTTP request — pair, unpair, serverinfo,
applist, launch, resume, cancel — so this is not just a launch-path change. The default is
unchanged, which makes the first block the check that actually matters.

### 18.1 Setting off (default) — regression check

- [ ] The wire value is still `0123456789ABCDEF`. Nothing about pairing, browsing, launching,
      resuming or quitting differs from a pre-change build.

### 18.2 Setting on

- [ ] `adb shell run-as com.limelight.debug cat files/uniqueid` gives this install's ID, and the
      wire value now matches it.
- [ ] **Already-paired host:** launch, resume and quit without re-pairing. Sunshine identifies
      paired clients by certificate, so this should hold — confirming it is the point.
- [ ] **Fresh pair:** unpair, pair again, stream. Exercises `uniqueid` on the pairing endpoints.
- [ ] **Toggle takes effect without restarting the app.** The preference is read per call for this
      reason. Two paths legitimately lag: box art keeps the ID captured when `AppGridAdapter` was
      built, and a running stream keeps the one it launched with. Everything else should switch
      immediately.
- [ ] **Two Moonlight clients, if available:** start a session from the other client and try to
      quit it from this one. Expected to fail now. **Record what actually happens** — this is the
      cost of the setting, and the summary string should describe real behaviour rather than a
      prediction.
- [ ] **Turn it back off** and confirm shared-ID behaviour returns against the same host with no
      re-pairing. A setting that cannot be reversed safely is worse than no setting.

### 18.3 Backups leave the identity out

Android's backup used to include `client.crt`, `client.key` and `uniqueid`, so a box restored from
another's backup was the same client to every host. They are now excluded, in the cloud backup and
in device-to-device transfer. The saved hosts are still backed up.

- [ ] **A restored install has to pair again.** This wipes the app's data, so use a box you can pair
      again. Run `adb shell bmgr backupnow <package>`, uninstall, and install the same build.
      Expect the hosts to be listed as not paired, and pairing to work. If no hosts come back, the
      box does not back the app up, and there was nothing to leak.

---

## 19. YUV 4:4:4 decoder profile survey

Not a feature test — the experiment that decides whether 4:4:4 negotiation is worth writing at
all. Debug builds now log every decoder's raw profile and level integers at decoder construction.

Raw integers because Android exposes no constant for HEVC RExt 4:4:4 or AV1 High 4:4:4, so there
is nothing to match `profileLevels` against from the SDK.

- [ ] **Shield TV:** capture the `Decoder capabilities:` logcat block and record the
      `video/hevc` and `video/av01` profile integers below.
- [ ] **Homatics Box R 4K:** same.
- [ ] Compare against the Codec2/OMX values for HEVC RExt 4:4:4 and AV1 High 4:4:4.

| Device | `video/hevc` profiles | `video/av01` profiles | Any 4:4:4? |
|---|---|---|---|
| Shield TV | *(fill in)* | | |
| Homatics Box R 4K | *(fill in)* | | |

If neither reports a 4:4:4 profile — the expected result — record that and leave 4:4:4 deferred.
H.264 High 4:4:4 alone is 8-bit and effectively unsupported by Android hardware decoders, so it
does not change the answer on its own.

---

## 20. ARMv8 crypto extensions on the 32-bit build

The config has always asked for `MBEDTLS_AESCE_C`, but `aesce.c` gates its whole body on
`MBEDTLS_ARCH_IS_ARMV8_A`, which `build_info.h` derives from `__ARM_ARCH >= 8`. The NDK compiles
`armeabi-v7a` as `armv7-a`, so on that ABI the file collapsed to a 684-byte stub containing no
crypto instructions, and both AES and GHASH ran through table lookups. The Homatics has been
paying that cost since the fork began; the Shield never did, because `arm64-v8a` satisfies the
gate on its own.

`moonlight-core/Android.mk` now raises `-march=armv8-a` for the crypto module on that ABI only.
Verified in the shipped release library: `mbedtls_aesce_crypt_ecb` contains 54 `aese.8`
encodings where it previously contained none. `llvm-objdump` renders them as `<unknown>` when
disassembling the linked `.so`, because link-time attribute merging leaves it marked `ARM v7`;
disassemble `aesce.o` instead, where they decode properly. The bytes execute either way — the
tag is metadata.

Measured with `psa-freeze-investigation/cryptobench.c`, a 32-bit binary on Cortex-A57, ns per
packet on the legacy path:

| Path | `armv7-a` | `-march=armv8-a` | |
|---|---:|---:|---|
| video, 1392 B | 36,933 | 6,683 | 5.5× |
| video, 1024 B | 27,396 | 4,934 | 5.6× |
| audio, 240 B | 3,247 | 729 | 4.5× |

Those are per packet on the receive threads, so at ~3,600 video packets/s the 32-bit build was
spending something like a fifth of a core on decryption alone. The numbers above are a proxy:
they were taken on the Shield running a 32-bit binary, not on the Homatics, whose Cortex-A55 is
a different core. The ratio should hold; the absolute figures will not.

Dispatch is runtime-guarded — `mbedtls_aesce_has_support_impl()` checks
`getauxval(AT_HWCAP2) & HWCAP2_AES` and falls back to tables — so a CPU without the extension
still decrypts correctly. What is *not* guarded is that clang may now emit ARMv8-A baseline
instructions elsewhere in that module, which would fault on a genuine ARMv7 CPU. The S905X4 is
ARMv8-A, so nothing in scope is affected, but this is the line to revisit if a 32-bit ARMv7
device is ever added.

- [ ] **Homatics: the stream still decrypts.** The whole risk is that the extensions are
      compiled in but the CPU or kernel does not advertise them, in which case AES silently
      produces garbage rather than falling back. Video failing is obvious; audio is not, so run
      the §5 check as well:
      ```bash
      adb logcat -d | grep -a "Failed to decrypt"   # must return nothing
      ```
- [ ] **Homatics: the extensions are actually being used.** If `HWCAP2_AES` is absent the build
      is correct but no faster, and the table path is still running:
      ```bash
      adb shell cat /proc/cpuinfo | grep -i features   # expect aes, pmull, sha1, sha2
      ```
- [ ] **Homatics: measure it.** Push the 32-bit `cryptobench` and confirm the ratio on the real
      SoC, rather than trusting the Cortex-A57 proxy above.
- [ ] **Shield TV: unchanged.** The `ifeq` is scoped to `armeabi-v7a`, so `arm64-v8a` should be
      byte-identical apart from unrelated changes. Confirm a stream still runs.

## 21. xow driver JNI binding

`xow_driver_jni.cpp` now exports only `JNI_OnLoad` and binds its twenty entry points with
`RegisterNatives`, where before each was an exported `Java_com_limelight_binding_input_driver_*`
symbol resolved by the runtime's name mangling. `GipCrypto::init()` takes the class instead of
calling `FindClass` on a hardcoded name. Verified in the built libraries for both ABIs: one
exported `JNI_OnLoad`, no `Java_*` symbols, and exactly four `com/limelight` strings — the block
of class names at the top of the file.

Nothing on a per-frame or per-report path changed. Once bound, a registered native and a mangled
one are the same function pointer; only the one-time resolution differs, and it moves from first
call to `System.loadLibrary()`.

What cannot be checked off a device is the class-initialisation order at load time. `FindClass`
initialises the class it returns, so binding `GipController` runs its static initialiser, which
calls `System.loadLibrary("xow-driver")` again on the thread already inside `JNI_OnLoad`. ART is
documented to recognise that by thread id and return success rather than deadlock, logging
`recursive attempt to load library`. Three classes here each load the library, so whichever the
app touches first takes that path for the other two.

- [ ] **Either device: the library loads at all.** Plug in the wireless adapter or a wired pad and
      confirm no `UnsatisfiedLinkError` and no hang. The recursion above, if ART did not handle it,
      would present as a hang inside the static initialiser, not a crash.
      ```bash
      adb shell setprop persist.log.tag '""'
      adb logcat -d | grep -aiE "xow-driver|recursive attempt|UnsatisfiedLink"
      adb shell setprop persist.log.tag S
      ```
      The `recursive attempt to load library` line is expected and is not a fault.
- [ ] **Either device: every entry point still binds.** A signature that drifted now fails at load
      rather than at first call, so a clean load proves all twenty. `Crypto: GipCrypto ready`
      confirms the crypto class resolved too — it is logged from `JNI_OnLoad` now, not from the
      first controller connect.
- [ ] **Wireless adapter: a pad still pairs and reports.** The security handshake is the only
      caller of `GipCrypto`, so pairing is what proves the class reference survived the move off
      `registerNative()`. Rumble and headphone audio exercise the rest of the table.
- [ ] **Wired pad: the static entry points bind.** `XboxWiredGipController`'s four natives are
      `static`, which `RegisterNatives` handles identically but which the mangled-name path
      reached through a different lookup. Confirm a cabled pad still enumerates.
- [ ] **Release build, not just debug.** `assembleRelease` and `lintRelease` pass and the release
      library exports the same single `JNI_OnLoad`, but that only proves it builds. R8 keeps the
      whole `driver` package, and the tables are matched by method name at runtime, so a release
      APK still has to be run on hardware to prove the binding holds under shrinking.

---

## 22. Guide button LED brightness

The intensity the driver sends at `startDevice()` is now the user's setting rather than a
hardcoded `0x14`, mapped from the presets in `PreferenceConfiguration.getGuideButtonLedValue()`:
off `0x00`, dim `0x0A`, normal `0x14`, bright `0x2F`. `normal` is what the driver sent before, so
an untouched install behaves exactly as it did. A fifth setting, "Battery level", starts at
`normal` and then moves the LED with each battery report — that is section 31's to verify; this
section covers the four fixed presets.

Two of those values are assertions about hardware that nothing off a device can settle.

**The range.** xow's comment here said brightness ran `0x00` to `0x20`, and that is what the code
was written against. MS-GIPUSB 3.1.5.5.7 Table 41 gives the intensity field as "0 - 47%" — so
`0x2F`, not `0x20` — and xone caps at 50. The spec is the better authority and `bright` uses it,
but no pad has been asked for a value above `0x20` here. A pad may honour it, clamp it silently,
or reject the message.

**The off pattern.** Zero brightness sends pattern `LED_OFF` rather than `LED_ON` at intensity
zero, because Table 42 makes pattern and intensity separate fields. That table also marks every
pattern except `On` as "not implemented by host" — which describes Microsoft's host, not the
device, so what the pad's firmware does with `0x00` is unverified. xone exposes the blink and fade
patterns through sysfs, which suggests pads accept them, but that is inference.

The setting is read once in `UsbDriverService.onCreate()`, so a change applies when the service is
next created — the next stream — not on re-plugging a pad. That is the existing behaviour of
`bindAllUsb` and `wiredPadAudio`, and is intentional, but it makes the test procedure
"change setting, leave the stream, start it again", not "change setting, re-plug".

- [ ] **Wireless adapter: each preset visibly differs.** Set each of the four in turn, restarting
      the stream between them, and look at the Xbox button. `dim` against `normal` is the pair most
      likely to be indistinguishable; if it is, the preset is not worth keeping.
- [ ] **`bright` is accepted at all.** The interesting failure is not "no brighter than normal" but
      the pad ignoring or rejecting the message. The driver logs what it sent, so compare the log
      against the pad:
      ```bash
      adb shell setprop persist.log.tag '""'
      adb logcat -d | grep -a "Guide button LED set to"
      adb shell setprop persist.log.tag S
      ```
      A `Failed to set initial LED mode` line instead means the pad refused it, and `bright` should
      drop to `0x20`.
- [ ] **`off` actually extinguishes it.** If the LED stays lit, the pad has ignored pattern `0x00`
      and the preset is a lie — try `LED_ON` at intensity `0x00` instead and record which works.
- [ ] **A pad that connects mid-stream picks the value up.** Pair a second pad after the stream has
      started; it goes through the same `startDevice()` and should match the first.
- [ ] **Cabled pad, wired GIP path.** Only reachable with `wiredPadAudio` on, and it is a different
      transport (`WiredController`) carrying the same value. Worth one pass to prove the second
      constructor path is wired up, not just the adapter's.
- [ ] **Both ABIs.** The change is in the shared driver, but the Shield is `arm64-v8a` and the
      Homatics `armeabi-v7a`, and only a run on each proves the JNI signature change
      (`createDriver` is now `(II)J`, and since section 31 `setLedNative` is `(JII)Z`) binds. A
      mismatch fails at library load, so the symptom would be the adapter not starting at all
      rather than the LED misbehaving.

---

## 23. Settings sub-screen navigation

Settings went from one scrolling list to a root of six navigation rows over one
`preferences_*.xml` each. `SettingsTreeTest` covers the resource shape — the key set, the
dependency edges, that no `<PreferenceScreen>` is nested — but none of the presentation.

- [ ] **Every screen opens and comes back.** Enter and leave all six with the remote; Back
      returns to the root, Back again leaves settings. Check on **both boxes**: the Shield is
      API 30 and the Homatics API 34, and `enableOnBackInvokedCallback` is now off for this
      activity so that one `onBackPressed()` serves both. If the Homatics leaves settings
      from a sub-screen in one press, that attribute did not take.
- [ ] **No screen opens as a centred dialog.** That would mean a nested `<PreferenceScreen>`
      slipped in where a plain `<Preference>` was intended — the framework shows those in a
      `Dialog` built from the theme, which never receives the activity's overscan padding.
- [ ] **The heading names the screen you are on.** `AppTheme` sets `windowNoTitle`, so this is
      a `TextView` in the layout rather than an action bar; if it is blank or stale the title
      is not being set on navigation.
- [ ] **Controllers opens cleanly with no pad and no USB host.** This is the dependency-crash
      path: all four `android:dependency` edges live in `preferences_controllers.xml`, and a
      dependent whose target is missing throws `IllegalStateException` as the screen binds.
      The four USB rows and their category should simply be absent.
- [ ] **Video & Display on a non-HDR10 panel** omits the HDR row, and toggling **Unlock all
      possible frame rates** rebuilds the frame rate list *in place* — the screen should stay
      on Video rather than dropping to the root.
- [ ] **Settings survive the move.** Several preferences changed file, which does not change
      their key but is exactly the change that would lose one if a key were mistyped. Set a
      non-default value on **Play audio on PC** (moved Host → Audio) and on **Stream
      encryption** (Advanced → Host), restart the app, and confirm both are retained.
- [ ] **Opening settings is not slower.** The decoder capability queries moved behind Video &
      Display, so the root should appear at least as fast as before, and any delay should now
      be on entering Video rather than on opening settings. Worth a look on the Homatics,
      which is the slower of the two to enumerate decoders.

---

## 24. Browse screen menus

The host menu and the app menu moved off the framework `ContextMenu` onto `MenuDialog`, the
same presenter the in-stream menu uses. The point of the change is that the framework chose
between an anchored popup and a centred dialog depending on whether the gesture carried
coordinates — so the *input device* decided what the menu looked like. `BrowseMenuLayoutTest`
covers which rows appear; none of it covers presentation, and the popup/dialog split is
precisely what a JVM test cannot see.

**Every check below must name the input device it was done with.** That is the variable the
old behaviour turned on.

- [ ] **The same dialog however it is raised.** On each box, open the host menu five ways —
      d-pad long-press on a tile, remote select on an *offline* host, mouse right-click,
      mouse long-press, and touch on the phone/tablet environment — and confirm all five give
      a centred dialog of identical size and position. Then do the same on an app tile. Any
      one of them appearing as a small list anchored beside the tile means a framework
      context-menu path is still reachable.
- [ ] **Host and app menus match each other.** Open one of each in succession and compare row
      height, text size and left inset. They now share `menu_item.xml`; if they differ, one is
      not using it.
- [ ] **They match the in-stream menu too.** Compare against the menu opened with Back during
      a stream. Same rows, same type. Note that the stream runs under `StreamTheme` and browse
      under `AppTheme`, so the dialog *frame* may legitimately differ; the rows must not.
- [ ] **Rows are legible and hittable from the sofa.** This is the reason the layout exists.
      Check at real viewing distance on the **Shield** and the **Homatics** separately — the
      `values-television` override takes `rail_item_height` from 56dp to 64dp, which is the
      row's minimum height, while the padding either side of the text is not scaled at all.
- [ ] **The offline icon still appears.** A host that is not answering shows
      `ic_pc_offline` beside the menu title. This moved from `ContextMenu.setHeaderIcon` to
      `AlertDialog.Builder.setIcon`, which is a different code path in the framework.
- [ ] **Hide and Show.** Hide an app, reopen its menu, confirm the row now reads **Show App**,
      and unhide it. Then check the running app: its menu must offer neither row unless it was
      already hidden, in which case **Show App** is still there. This replaced a checkable
      menu item, so the state is now carried by the wording alone.
- [ ] **Create Shortcut only with box art.** Open an app's menu the moment the grid appears,
      before artwork has loaded — the row must be absent — then again once it has. The bitmap
      is read from the cell, and the row exists only when there is one.
- [ ] **Polling does not rebuild the band under an open menu.** Open a host menu and leave it
      for at least one poll interval. The host band must not redraw beneath it. Then dismiss
      it **by choosing a row**, and separately **with Back**, and confirm hosts start updating
      again both times — this used to hang off `onContextMenuClosed` and now hangs off the
      dialog's dismiss listener, which is the case a cancel-only listener would have missed.
- [ ] **Quit from the app menu still suspends grid updates.** Quit a running app and watch the
      grid: it must not flicker back to showing the app as running before the poll catches up.
- [ ] **The in-stream menu's Back still walks up one level.** Open it, enter **Controllers**,
      press hardware Back — it must return to the top level of the menu, not to the stream.
      The submenu-reopening listener moved into `MenuDialog`, so this is the regression check
      for that move.

---

## 25. H.264 `level_idc` patching on the Homatics

Upstream disabled the SPS `level_idc` and constraint-flag rewrites on Oreo and later in
`68adf9ec` (2026-09-01). **That change is deliberately not taken here.** This section records why,
and the one measurement that would settle whether it is safe to take.

The constraint-flag half needs no test. Setting flags 4 and 5 was only for `omx.intel`, an x86
decoder that this ARM-only build can never meet, and has been removed. Clearing them stays, on every
device, as it always has here.

The `level_idc` half is the live one, and it is narrower than it looks. Three conditions must all
hold before it runs:

1. **H.264 only.** The block sits inside
   `decodeUnitType == BUFFER_TYPE_SPS && (videoFormat & VIDEO_FORMAT_MASK_H264)`. HEVC and AV1
   never reach it.
2. **RFI off.** It is gated on `!refFrameInvalidationActive`.
3. **1080p60 or below**, for the branch that matters — above 1920x1080 the code falls through to
   *"Leave the profile alone (currently 5.0)"* and patches nothing.

**Which box that selects is not obvious, and it is the opposite of the usual answer.** The Shield
never runs this: RFI is active there for both codecs (measured 2026-08-10, see §15.2), so the gate
stays shut whatever the resolution. The Homatics does run it, because every Amlogic RFI enablement
in `MediaCodecHelper` sits inside the Amazon Fire OS block —
`hasSystemFeature("amazon.hardware.fire_tv") || MANUFACTURER == "Amazon"`. The Homatics is neither,
so `isAmlogicRfiSafe` stays `false`, `c2.amlogic` never enters `refFrameInvalidationHevcPrefixes`,
and Amlogic is never added to `refFrameInvalidationAvcPrefixes` at all. `c2.amlogic` *is* in
`amlogicDecoderPrefixes`, so even advertised low-latency support takes the
*"Not enabling HEVC RFI on unconfirmed Amlogic decoder"* path.

So the exposure is exactly: **Homatics, H.264, 1080p60 or below.** On a 1080p60 panel that is the
`levelIdc = 42` branch.

What the hint buys, at 1080p (8160 macroblocks):

| Level | `MaxDpbMbs` | Permitted DPB frames |
|---|---:|---:|
| 4.2 (patched) | 34,816 | 4 |
| 5.0 (unpatched) | 110,400 | 13 |

That is a *ceiling*, not a request, which is why the change is probably harmless — and why
"probably" is not good enough to act on blind. Three other fields already ask for far less, and
none of them is touched by upstream's commit: `num_ref_frames` is patched to 1 under the same RFI
gate (upstream pointedly does **not** add its Oreo check to that one), `max_dec_frame_buffering` is
set to `num_ref_frames`, and `num_reorder_frames` is set to 0 unconditionally, outside both gates.
A conformant decoder needs one DPB frame regardless of level.

The hint therefore only bites on a decoder that ignores `num_ref_frames` *and* the VUI bitstream
restrictions and sizes its buffers from the level alone. The code comment asserts such decoders
exist — *"Some decoders rely on H264 level to decide how many buffers are needed"* — and Amlogic is
the family this file already distrusts on exactly this axis: `decoderSupportsRefFrameInvalidationHevc()`
warns of *"huge latency penalties … Old Amlogic decoders are known to have this problem"*, which is
why `isAmlogicRfiSafe` defaults false. The one decoder that can reach this code is the one with the
worst reputation for it.

**The level also caps bitrate, which the table above leaves out.** `level_idc` sets `MaxBR` and
`MaxCPB` as well as `MaxDpbMbs`. For High profile, level 4.2 allows 62.5 Mbit/s; 5.0 allows
168.75 Mbit/s. The bitrate slider goes to 150 Mbit/s, so a Homatics streaming H.264 at 1080p60
above about 62 Mbit/s receives an SPS that the stream itself violates. A decoder that sizes its
*input* buffers from the level, rather than its DPB, could truncate or stall on a large IDR
frame. That would show up as corruption or a hitch on keyframes, not as added latency. This is
the likeliest reason for upstream to drop the patch on modern Android, and the one case where
taking `68adf9ec` would fix something rather than only remove a hint. It has not been observed.
The checklist item below tests it.

**Note the asymmetry before spending a session on this.** Except for the bitrate case above,
taking `68adf9ec` deletes a defensive hint and gains nothing — there is no performance, size or
clarity win on the table. Even a clean
measurement only upgrades the finding from "unknown" to "safe to take", never to "worth taking".
Run this out of curiosity about the decoder, or to close the question; not to unblock anything.

- [ ] **Confirm the patch is actually firing.** Without this the rest measures nothing. Remember
      the box silences the main log buffer by default:
      ```bash
      adb shell setprop persist.log.tag '""'
      adb logcat -c && adb logcat -d | grep -a "Patching level_idc"
      adb shell setprop persist.log.tag S
      ```
      Expect `Patching level_idc to 42` at 1080p60. Nothing means one of the three conditions above
      is not met — check which before going further.
- [ ] **Confirm the codec is H.264, not HEVC or AV1.** The likeliest reason for silence above.
      ```bash
      adb shell dumpsys media.metrics | grep -a "c2.amlogic"
      ```
      `c2.amlogic.avc.decoder` is the case this section is about; `hevc` or `av01` means the patch
      is inert and there is nothing to measure.
- [ ] **Confirm RFI is off**, which is what opens the gate: the absence of
      `will use reference frame invalidation` for the chosen decoder in logcat. If it is present,
      the patch is not running and the finding does not apply.
- [ ] **Measure with and without.** Comment out the `levelIdc = …` assignments in
      `MediaCodecDecoderRenderer.patchH264Sps()` — the first
      `if (!refFrameInvalidationActive)` block, the one that logs `Patching level_idc`. Leave the
      second such block (`num_ref_frames`) and the VUI restrictions below it alone: those are what
      upstream keeps, so changing them would measure something else entirely. Compare
      decoder latency between builds. **Harvest the end-of-stream summary, not the overlay**, per
      the standing rule.
- [ ] **Take several runs per build.** The session summary reports integer-millisecond means, which
      are coarse enough that identical configurations have differed by several milliseconds run to
      run. If `perf/latency-histogram` is available, its microsecond percentile histograms are the
      better instrument here and turn a four-run guess into one run.
- [ ] **High bitrate, patched build only.** H.264, 1080p60, bitrate at 100 Mbit/s or above, on a
      scene that forces large keyframes (fast camera movement, or open the in-stream menu and
      request a keyframe repeatedly). Watch for blocking or smearing that clears on the next
      keyframe, or a hitch on each keyframe, and check logcat for codec errors. If any of these
      appear and go away at 50 Mbit/s, the level patch is breaking the decoder's input sizing,
      and that is a reason to take `68adf9ec` on its own.
- [ ] **Negative control: the Shield is unchanged.** RFI is active there, so neither build should
      differ at all. A difference on the Shield means the experiment changed something other than
      what it intended.

**If decoder latency is unchanged**, the Amlogic decoder honours the VUI restrictions, `68adf9ec`
is safe, and this section can be closed as "no longer a reason to diverge" — the patch may still be
kept, since it costs nothing. **If it rises**, the hint is load-bearing on this box, the divergence
from upstream is justified permanently, and that fact belongs in `MediaCodecHelper` next to the
other Amlogic buffering notes.

---

## 26. Host tile badge centring

The offline badge and the pairing padlock sat low on the host tile. This was a geometry error, not
a matter of taste, and it was introduced by the browse-UI rework: `pc_grid_item.xml` used to place
the badge with a hand-tuned `layout_marginTop` of 28dp, which put it in the middle of the monitor's
*screen*; `host_tile.xml` replaced that with `layout_gravity="center"`, which puts it in the middle
of the icon's *box*.

Those are not the same point. `ic_computer` draws the screen aperture across y 4..16 of its 24-unit
viewport, so the screen's centre is at 10, while the box centre is 12 — the stand below the screen
is what pulls the box centre down. The badge therefore sat two viewport units low.

Measured off the vector paths at the shipped `values-television` sizes (96dp icon, 52dp badge), in
icon viewport units, screen aperture 4.00..16.00:

| | before | after (8dp rise) |
|---|---|---|
| offline triangle | 6.58..**16.88** — base over the bottom bezel | 4.58..14.88 — inside the screen |
| pairing padlock | 6.04..**17.42** — body over the bezel and stand | 4.04..15.42 — inside the screen |
| bbox centre (want 10.00) | 11.73 | 9.73 |

The fix is `host_tile_badge_rise`, a bottom margin on both the badge and the spinner — FrameLayout's
centre gravity subtracts the bottom margin, so a margin below lifts the child. It is two viewport
units of the icon, so 6dp at the 72dp default and 8dp on a television's 96dp.

**What a device still has to settle.** The correction above centres each badge's *bounding box* on
the screen. It does not correct for where the ink sits inside that box, and an upward triangle is
bottom-heavy: two thirds of its area lies below the middle of its own box, which puts the offline
badge's centre of mass at 11.48 rather than 10.00 even after the lift. On a desk render it reads as
centred. Across a room it may still read as low.

- [ ] **Offline badge, on a television at viewing distance.** Does the triangle read as sitting in
      the middle of the screen, or still low? If low, the remaining lift is a taste call: the apex
      reaches the top bezel at about 2.4 further viewport units, so there is roughly 7dp of headroom
      on a television before it starts to look high instead.
- [ ] **Padlock, same view.** It is near-symmetric and its mass sits at 10.85, so it should need
      nothing. If the triangle is nudged further, check the padlock has not been dragged with it —
      they share `host_tile_badge_rise`.
- [ ] **Probe spinner.** It moves with the badge by design, so that the two land in the same place.
      Confirm it still looks centred while a host is being probed, which is the state it is the only
      thing visible in.

Nothing here is measurable off-device: it is entirely how the tile reads on a set at three metres.

---

## 28. Per-frame latency percentiles

The session means reported at teardown — `Average end-to-end client latency` and
`Average hardware decoder latency` — cannot answer the question they look like they answer. Both
are integer milliseconds accumulated per frame, so a frame that genuinely took 0.9 ms contributed
zero, and both are means, so a stream where every frame takes 5 ms is indistinguishable from one
where most take 2 ms and a handful take 200. Debug builds therefore also record three
`LatencyHistogram`s and report percentiles in microseconds. They are absent from release: R8
strips the class entirely, and the release APK is byte-identical with and without them.

Measured on the **Shield TV**, 2026-08-24, debug build of `deps/common-c-psa-crypto`, Steam
streaming from Turk-PC at 3840x2160x60. Six runs in two batches.

| Run | Hold | recv→enqueue p50 / p99 | decoder p50 / p99 | end-to-end p50 / p99 | decoder p99.9 / max |
|---|---|---|---|---|---|
| 1 | 90 s | 2.82 / 3.84 | 1.54 / 5.12 | 4.61 / 8.19 | 73.73 / 198.68 |
| 2 | 90 s | 3.07 / 5.63 | 3.58 / 10.24 | 7.17 / 12.29 | 81.92 / 150.53 |
| 3 | 90 s | 3.33 / 5.63 | 1.79 / 5.12 | 5.63 / 9.22 | 98.30 / 163.95 |
| 4 | 90 s | 3.33 / 5.63 | 1.92 / 3.84 | 5.12 / 7.68 | 61.44 / 151.74 |
| corr1 | 90 s | 1.79 / 3.58 | 9.22 / 14.34 | 11.26 / 14.34 | 40.96 / 187.78 |
| corr2 | 150 s | 2.82 / 4.61 | 9.22 / 12.29 | 11.26 / 15.36 | 61.44 / 163.05 |

All values milliseconds; ~6,240 frames per 90 s run. Percentile figures are the *upper* bound of
the containing bucket, which is 9–12% wide at these magnitudes, so `p99<12.29` means "somewhere
between about 11.0 and 12.29" — the reported figure is never optimistic, which is why the column
headings carry a `<`.

**In this table, read p50, p90 and p99 and ignore p99.9 and max** — see the teardown artefact
below, and the fix that followed it.

**This table was recorded with the performance overlay visible, and its three columns were not
collected under the same conditions.** At the time, the decoder and end-to-end histograms could
only record while `perfMetricsEnabled` was set — that is, while the overlay was up — because their
data source, `takeDecodeStartDelta()`, was gated on it. The receive-to-enqueue column was never so
gated. So the runs above necessarily had the overlay on, which CLAUDE.md warns perturbs what it
measures (a second composition layer, and a dozen resource lookups plus three JNI calls a second on
the decode thread), and the first column covers a slightly larger frame population than the other
two — the overlay flag is only latched at the 1 Hz window rollover, so roughly the first second of
each run has receive-to-enqueue samples and no decoder samples.

**Fixed.** Both gates are now `BuildConfig.DEBUG` alone, matching the trace markers alongside them,
so a debug run with the overlay **off** fills all three histograms. That is the configuration
CLAUDE.md asks for when benchmarking: harvest the end-of-stream summary rather than the overlay, so
the measurement's own cost is not attributed to the change. **Do not compare a figure from the
table above against one measured overlay-off** — re-baseline first, and note the overlay state of
every run from here on.

**The receive-to-enqueue and end-to-end columns also include a self-test that is no longer there.**
Debug builds defined common-c's `LC_DEBUG` until section 45, and with it the receive thread dropped
and rebuilt a packet of every frame that carried parity, after waiting for one packet more than it
needed. How much of the 2.8–3.3 ms that accounts for is not known. The decoder column starts after
the hand-over, so the test is not inside it.

None of these figures see the display. Decode-complete to on-screen is measured from outside the
app with `dumpsys SurfaceFlinger --latency` in §30, which is also where the Shield's handling of the
PTS these histograms key on is recorded.

### The recurring frame-loss event is HDR, not the network

Every run reports exactly one loss event of 4–5 frames. That regularity is the tell: real network
loss is not that punctual. Debug builds now log the position of each loss event in the session,
and it is always the same:

```
Display HDR mode: enabled
Codec recovery attempt: 1
Frame loss at t+0.057s: 4 frames
```

The host enables HDR as the stream starts. `Game.setHdrMode()` forwards that to
`MediaCodecDecoderRenderer.setHdrMode()`, which promotes `codecRecoveryType` to
`CR_RECOVERY_TYPE_RESTART` because HDR metadata can only be applied by recreating the codec. The
restart drops the frames in flight, and the gap in the host's frame numbering is what
`updateFrameTracking()` counts as loss.

So `4 lost in 1 events` is a fixed cost of starting an HDR stream, not a link problem. Two
consequences:

- Do not read the loss counter as a network health signal on this box without checking the
  timestamp first. A loss at t+0 is this; a loss later is not.
- The restart is avoidable when the metadata is known beforehand. Since section 45 the app remembers
  what each host announced and configures the codec with it from the start.

### The decoder tail is the disconnect, not the stream

**Superseded finding.** The p99.9 and max figures above were first read as a recurring stall — six
frames per run over ~74 ms, inferred as "a stall every fifteen seconds". That inference was wrong.
It counted the tail samples without checking whether they were spread out, and they are not.

Logging each sample's position showed all of them inside one ~90 ms window, with monotonically
decreasing times — one stall draining a backed-up queue, not many stalls:

```
Slow frame at t+164.717s: 163.05ms in decoder
Slow frame at t+164.733s: 158.867ms
...
Slow frame at t+164.837s: 51.978ms
```

The window is the test harness pressing BACK to open the disconnect menu. Confirmed causally by
changing only the hold length: a 90-second hold puts the burst at t+104.8s, a 150-second hold puts
it at t+164.7s, and in both the burst follows the `TEARDOWN: pressing BACK` marker in logcat.
Opening the game menu stalls the decoder for roughly 190 ms while frames queue behind it.

Therefore:

- **No frame exceeded 50 ms in 150 seconds of actual streaming.** Every sample above the 50 ms
  logging threshold in corr2 belongs to the teardown burst.
- p50, p90 and p99 are unaffected — 13 teardown samples in 9,843 frames cannot reach the 99th
  percentile — and are the numbers to compare a change against.
- p99.9 and max are pure artefact **in the table above**, which was recorded before the fix
  below, and mean nothing there.

**Fixed.** `Game.showGameMenu()` now calls `MediaCodecDecoderRenderer.freezeLatencyHistograms()`,
which stops all three histograms recording at the last moment the numbers still describe
streaming. Previously they ran until `prepareForStop()`, which is after the stall. The menu stall
itself is real, but it happens once the user has decided to stop streaming, so excluding it costs
nothing.

Runs taken after this change should show p99.9 and max within a few multiples of p99 rather than
30–100×. **If a run still shows the old shape, the freeze did not happen** — check that the
teardown went through the menu rather than some other path, and treat the tail as suspect until
that is explained. Do not compare a tail figure from the table above against one measured after
the fix.

### Open: the decoder p50 quadrupled between batches

Runs 1–4 hold a decoder p50 of 1.54–3.58 ms. corr1 and corr2 both sit at 9.22 ms, with
end-to-end p50 rising 4.61–7.17 → 11.26 ms. The two batches are each internally consistent, so
this is a state change between them, not noise.

Two candidates, not separated:

- [ ] **HDR.** Both corr runs logged `Display HDR mode: enabled`. Runs 1–4 were harvested before
      that line was in the grep, so their HDR state is simply unknown. 10-bit HDR decoding is
      genuinely more work, and a 4× decoder time is not an unreasonable cost for it.
- [ ] **A display renegotiation.** The box dropped into the Daydream screensaver between the two
      batches and had to be woken. Exiting the screensaver renegotiates HDMI, and the box may not
      have returned to the mode it was in.

Re-run both batches back to back, grepping for the HDR line in each, before reading anything into
the difference. Until then do not compare a number from batch 1 against one from batch 2.

---

## 29. Overlay sparklines

The overlay grew time-series plots: incoming against rendered frame rate on one axis, network
latency on a second, and decoder time on a third in debug builds. They replace the four text rows
that carried the same figures, so the overlay stays about the size it was. Three things about them
cannot be settled without a device.

### 27.1 Does the plot view add a composited layer?

**Expected: no. Verify before believing it.**

§14 measured one layer with the overlay off and two with it on. That step is the app's *window
surface* becoming non-empty, not the `TextView` being a layer of its own — the reasoning is in the
layout comment above `performanceOverlayContainer`, and it means the text and the plots, being
sibling views in one window, should still come to two layers together.

Repeat §14's check with the overlay up and confirm `2 layers in a scratch buffer`:

```bash
adb shell dumpsys SurfaceFlinger | grep -i "layers in a scratch buffer"
```

**If it reads 3, the split into two sibling views is wrong** and the text and plots must be drawn by
a single custom view instead. Nothing else about the change needs to move.

### 27.2 Is a sparkline legible from a sofa?

The plots are sized by constants at the top of `SparklineView` — `PLOT_HEIGHT_DP` 34,
`STROKE_WIDTH_DP` 2, `LABEL_SIZE_SP` 12 — and the container is a fixed `260dp` wide in
`activity_game.xml`. Those are a starting point chosen on a monitor, which is the wrong instrument.

Stream to the Shield, sit where you normally sit, and check: can you tell the two frame-rate lines
apart by colour (cyan incoming, amber rendered), and can you see a single-sample spike? Adjust the
constants and record what worked. This is the one part of the change no amount of local checking
can settle.

### 27.3 What does the overlay actually cost now?

This became measurable only after `3e708f65`, which made the latency histograms fill with the
overlay off. Before that, the decoder and end-to-end percentiles could only be collected while the
overlay was up, so the overlay's own cost could never be isolated.

Run 90 s overlay-off and 90 s overlay-on and diff the percentiles:

```
Stream latency [...]: Decoder: n=... p50<... p99<...
Stream latency [...]: End to end: n=... p50<... p99<...
```

Do it on this branch and on its parent, which gives both the overlay's absolute cost and whether
the plots made it worse. The expectation is that they did not, and may have helped: four
`getString()` lookups and four rows of `StaticLayout` came out, two or three 64-point polylines
went in. **Expectation, not measurement** — record the real numbers here.

Note the plots add nothing to the frame path either way. Every value they draw was already computed
for the text at the 1 Hz window rollover; the plots add a float store per series per second and an
`invalidate()`.

---

## 30. SurfaceFlinger never drops a stale frame on the Shield

**Measured 2026-09-11 on the Shield TV**, release build `com.limelight.unofficial` 12.1 (314),
4K HEVC 10-bit HDR at 60 fps from Turk-PC, display mode 23 (3840x2160 @ 60.000 Hz), thermal
status 0. Everything below came from read-only `dumpsys` during a live session; nothing in the
app was changed to take it.

### How to see it

SurfaceFlinger keeps a ring of the last 511 frames per layer (8.517 s at 60 Hz), read-only:

```bash
adb shell "dumpsys SurfaceFlinger --latency 'SurfaceView - com.limelight.unofficial/com.limelight.Game#0'"
```

(`com.limelight.debug` for a debug build. The whole remote command is double-quoted: `adb shell`
joins its arguments with spaces and the device's shell splits them again, so single quotes alone
leave `--latency` with the argument `SurfaceView` and the dump returns only the refresh period.)
The first line is the refresh period; every other line
is `desiredPresent actualPresent frameReady` in nanoseconds of `CLOCK_MONOTONIC`. Two derived
figures are worth computing:

- **present-to-present** — successive `actualPresent` deltas. A healthy stream is 16.67 ms with a
  handful of 33 ms repeats; anything longer is a stall.
- **ready→present** — `actualPresent − frameReady`, the time from decode complete to on screen.
  The floor is the phase between decode completion and the next vsync, 13–27 ms here; every
  16.7 ms above that band is a whole frame sitting in the BufferQueue.

Sample at most 8.3 s apart and de-duplicate rows on `actualPresent`; overlap is harmless, holes
are not. The ring is 8.517 s long and `adb` adds ~50 ms, so dumps 8.5 s apart leave two to four
frames in neither ring, and each hole reads as a 50–83 ms "stall" on the dump boundary — 20 of 24
boundaries did on 2026-09-12. A hole is told from a stall by the rows either side: its PTS gap
equals its present gap and submit→present is unchanged, i.e. nothing was queued and nothing
recovered. The 67 ms stall that one of 21 dumps landed on the day before was real (PTS gap 16 ms
against a 68 ms present gap, then 12 s of backlog); the dumps themselves did not stall the stream
in 24 attempts, so the `mStateLock` worry is unfounded.

### What the dump showed

**Column 1 is the stream PTS, not the render timestamp.** Every `desiredPresent` read around
`387098305000` ns, i.e. 387 s — the age of the session — while `actualPresent` read `1.728e15`,
twenty days of uptime. That is moonlight-common-c's `enqueueTimeUs` (`PltGetMicroseconds()`,
`CLOCK_MONOTONIC_RAW` minus a start time) scaled ×1000, which is exactly what the codec does with a
buffer's PTS. The app never passes it: min-latency releases with `System.nanoTime()`, the
never-drop modes with `0`, balanced with the vsync time. Two more things pin it as the PTS rather
than any of those: the column's deltas tracked the network cadence (16.7 ms) through a burst in
which decode output came 7.5 ms apart, and it kept the network cadence through the 20:54:29 HDR
codec restart. NVIDIA's ACodec logs `Enable timestamp filtering for Video Decoder` at every codec
start; that is the substitution.

**So the drop window is never met.** `BufferQueueConsumer::acquireBuffer` drops the older of two
queued buffers only if the newer one's timestamp lies in `[expectedPresent − 1 s, expectedPresent]`;
the SDK javadoc for `releaseOutputBuffer(int, long)` describes the same window and says that
outside it "it will not drop frames". A timestamp hundreds of seconds old is outside it, so
SurfaceFlinger shows every queued frame, one per vsync, in order. The consequences were all in the
dump:

| t (s) | present gap | PTS gap | ready→present after | reading |
|---|---|---|---|---|
| 8.65 | **67.7 ms** | 16.3 ms | 54 ms for ~12 s | Local stall (frames were decoded on time); two frames stayed queued until source-side gaps at 20.7 s freed slots |
| 30.3 | 33.3 ms | 27.4 ms | 35 → 14 ms over 45 s | One late frame; one vsync of extra latency drained only by clock drift at ~0.45 ms/s |
| 248.1 | 33.3 ms | 17.7 ms | 12 → 25 ms | Phase wrap: the host runs ≈59.98 Hz against 60.000; benign, one repeat per ~60 s |

Baseline pacing was otherwise tight: over 8,560 unique frames p99 present-to-present was
17.4 ms and 99.7 % of intervals were a single vsync. The problem is not the stalls, which are
rare; it is that nothing ever recovers from one.

### What changed

`PresentationTimestamps` draws the PTS from `System.nanoTime() / 1000` in min-latency pacing —
`CLOCK_MONOTONIC`, the clock SurfaceFlinger compares against — so whatever the Shield substitutes,
the newer of two queued frames is timely and the older is dropped. The other modes keep the
session-relative PTS: the never-drop modes must stay outside the window, and balanced never queues
two. Section 28's `takeDecodeStartDelta()` keys on the PTS by equality and is unaffected. Debug
builds now also count frames the display actually presented (`totalFramesPresented`, from the
codec's render callback) and show it against frames released, in the overlay and the summary.

Cost: one `System.nanoTime()` per decode unit on the submit thread in min-latency, plus a static
call and a branch; the other modes gain the branch. No allocation. The output loop is untouched.

### Verified — Shield, release build, min-latency

**Measured 2026-09-12**, release build `com.limelight.unofficial` 12.1 (314) carrying this change,
same host, stream and display mode as above, thermal status 0. 24 dumps at 8.5 s over 205 s,
12,182 presented frames, taken during a live session that was not paused or otherwise touched.
A release build carries the PTS change but not the debug-only presented counter, so two boxes
below wait for a debug build.

- [x] **Column 1 moves clocks.** `desiredPresent` read `1816024.75 s` against `/proc/uptime`
      1816033 s — `CLOCK_MONOTONIC`, where the day before it read the session's 387 s. It sits
      32–37 ms behind `actualPresent`: ~8 ms of decode (`frameReady − desiredPresent`) plus the
      ready→present phase, so inside the 1 s window with 960 ms to spare. That it moved at all also
      says the session was in min-latency pacing, the only mode that draws from this clock.
- [x] **Backlogs clear at once.** ready→present never exceeded **29.5 ms** in 12,182 frames — at
      most the phase wait, never a whole frame queued — where the day before a single event held
      54 ms for 12 s and 35 ms for 45 s. Nineteen rows went missing at normal pacing, which is
      SurfaceFlinger dropping the older of two queued frames, and after every one of the nineteen
      the next row's ready→present fell from ~27 ms to ~12 ms and submit→present from 35 to
      20 ms: the extra vsync is shed the moment a newer frame is available, not 40 s later.
- [ ] **The presented counter discriminates.** Needs a debug build; not exercised. Over a window
      containing at least one drop, `released − presented` in the summary must move with
      `released − rows in the dump` (only latched frames produce rows). The SDK warns the callback
      "can be significantly delayed and batched" and that frames "may have been rendered even if
      there was no callback", and AOSP's `FrameRenderTracker` on ACodec cannot always tell a
      consumer-dropped frame from a rendered one. **If the counter reads 0 while rows go missing,
      delete the row and the counters** — a metric that can be wrong is worse than none. The dump
      stays as the verification either way.
- [ ] **Gating holds.** Needs a pacing-mode change, which ends the session; not exercised. In
      cap-FPS, column 1 still reads session seconds and `released − presented` stays 0. A drop
      there would be the change reaching a mode it must not.
- [x] **The decoder accepts the new base.** 30+ minutes continuous at 60 fps from a PTS starting
      at 1.8e12 µs, 99.54 % of intervals a single vsync (99.7 % the day before, before the phase
      hunting described below), no crash in the dropbox, no stall that could be a "Waiting for
      IDR" loop. `LimeLog` is stripped from release, so logcat has nothing to add. Whether an HDR
      restart or a flush occurred during the window is unknown; neither was provoked.
- [x] Nothing in §28's percentiles moves: `USE_FRAME_RENDER_TIME` is compiled out and the
      decode-time accounting is `BuildConfig.DEBUG`-only, so no release code reads the PTS as a
      clock, and §28's ring matches on it by equality.

**What the drops cost.** Between 144 s and 172 s the host's frame phase sat within network jitter
(±3 ms) of SurfaceFlinger's latch deadline, and the mode hunted: a frame arriving early enough to
share a vsync with its predecessor dropped the predecessor and put ready→present at ~12 ms; a
frame arriving a hair late repeated its predecessor and put it back at ~27 ms. Fifteen drops and
fifteen repeats in 28 s, about one visible hiccup a second. Before this change the 27 ms state was
absorbing — no drops, so no hunting, but a vsync slower until drift moved the phase. That trade is
what min-latency pacing promises, and the other three modes are untouched; it is recorded here so
that the hiccups are not mistaken for a regression when they show up in the overlay. Outside that
window, and in 38 of the 56 repeats, the gaps were the host's: PTS gap equal to present gap, one
second of frames at a 33 ms cadence around 154 s, nothing queued on this side.

**The phase itself is the larger number.** For most of the 205 s ready→present sat at 25–28 ms,
the unlucky end of the band: frames completed decode just after the latch and waited nearly a full
vsync, so 27 of the 35 ms from submit to screen was waiting. The 12 ms phase, seen for 504 frames,
is the same pipeline 15 ms faster. That is phase alignment between host capture and this
display's vsync, not anything this change controls, and it is the next thing worth measuring.

### To verify — Homatics, debug build, min-latency

Regression only. Amlogic's stack is presumed to pass the render timestamp through, in which case
the PTS change is invisible to SurfaceFlinger there; what needs checking is that the decoder does
not object to a PTS that starts at ~1.7e12 µs.

- [ ] `adb shell setprop persist.log.tag '""'` first, or nothing below is visible; restore
      `persist.log.tag S` afterwards.
- [ ] Stream starts and stays up; no PTS-related complaint from the vendor decoder in logcat.
- [ ] The same dump (`com.limelight.debug` layer) shows a sane column 1 and the usual
      ready→present band.
- [ ] Presentation gaps in the overlay are no worse than before.

Not attempted here: whether the Shield also substitutes the PTS for the `0` the never-drop modes
pass. It does not matter to the fix — those modes keep a PTS outside the window either way — but
it would say whether "never drop" was ever more than an accident of the PTS base on this box.

---

## 31. Guide LED following the battery

"Battery level" is a fifth value of the Xbox button brightness setting. The guide LED is
monochrome, so following the battery means brightness steps, taken from the presets so each one is
a level the user has already seen: full → bright `0x2F`, medium → normal `0x14`, low → dim `0x0A`,
and critical → a **slow blink** (`LED_BLINK_SLOW`, `0x04`) at normal intensity, because a warning
has to look like one and a dimmer steady LED across a room does not. A pad with no battery fitted
(type 0, running off its cable) goes bright. Before the first report, and for any level the spec
does not define, the pad shows the normal start value. The ladder is `GuideButtonLed.forBattery()`,
on the Java side so it is tested; the native side only applies what it is handed and refuses a
pattern outside `enum LedMode`.

The LED command is now built in one place, `Controller::applyLed()`: `startDevice()` applies
whatever is stored, and `Controller::setLed()` — the new `setLedNative` JNI entry — stores the
battery ladder's command and sends it if the device has started, or leaves it for `startDevice()`
if not, since a command sent in Arrival goes unanswered.

Also fixed on the way: on the cabled path the read thread runs before the Java object exists, and a
status that landed in that window used to arm the driver's change filter with nobody listening, so
Java heard nothing until the battery actually moved — hours, on a full pad. The filter now stays
unarmed until a report is delivered; MS-GIPUSB 2.2.9 has the pad repeat status every second for its
first ten seconds, so the next one is at most a second away.

Nothing here is on a per-frame path: one GIP frame per *level* change, on the driver's read thread,
deduplicated against charge-only changes. Like section 22, the setting is read once in
`UsbDriverService.onCreate()`, so the procedure is "change setting, leave the stream, start it
again".

- [ ] **The LED steps down over a discharge.** With "Battery level" set, run a pad down: bright at
      full, visibly dimmer at medium, dimmer again at low. Each step is one log line:
      ```bash
      adb shell setprop persist.log.tag '""'
      adb logcat -d | grep -a "Guide button LED set to"
      adb shell setprop persist.log.tag S
      ```
      One line per level change, and none for a charge-state-only change (plug and unplug the
      cable at a steady level): `GipController` deduplicates against the last command sent.
- [ ] **Critical actually blinks.** Table 42 marks every pattern except On as "not implemented by
      host" — which describes Microsoft's host, not the pad — so whether a pad honours
      `LED_BLINK_SLOW` is unverified, and xone's exposing the patterns through sysfs is inference
      rather than proof. If the pad sits steady at `0x14` instead, or logs `Refused`/no ack, try
      `BLINK_MED`, `BLINK_FAST` and the two `FADE`s in turn and record which of them reads as a
      warning; only if none does, fall back to `PATTERN_ON` at `0x04` and note that critical then
      reads like "dim". The spec also has hosts wait for two consecutive critical reports before
      warning the user; the LED reacts to the first.
- [ ] **A battery-less cabled pad goes bright.** Type 0 in the status byte, whatever the level
      field says (the spec has such a pad report critical in the level bits). Needs a pad with the
      pack removed, on the wired GIP path (`wiredPadAudio` on).
- [ ] **A pad pairing mid-stream picks the ladder up.** Its first status after `startDevice()`
      drives it; nothing about the setting is per-pad.
- [ ] **The cabled pad, wired GIP path.** Same ladder through `WiredController`, plus the
      first-status fix above: the LED should reflect the pad within a couple of seconds of it being
      claimed, not only after the battery next moves.
- [ ] **Both ABIs load.** `setLedNative` is a new `(JII)Z` entry in the controller's JNI table; a
      mismatch fails at library load, so the symptom is the adapter or cabled pad not starting at
      all rather than the LED misbehaving.

---

## 32. moonlight-common-c `41cedb8`

Fifteen upstream commits past `62e0663`, plus nanors `a9b1636`. Builds for both ABIs with patches
0002, 0004 and 0005 applied unchanged; not yet run on either box. Nothing here touches the video
receive, FEC or depacketizer paths — the nanors change is bounds checks in setup and x86-only CPU
detection, and its NEON decode loop is unchanged — so the checks are about input and session
setup. Numbered 32 because §31 is taken on the open input-buffer branch.

- [ ] **A stream starts against every host in use.** The RTSP parser was rewritten for spec
      compliance (`aeba988`); a host whose replies leaned on the old leniency would fail at
      session setup, before any video, with an RTSP error in logcat.
- [ ] **A second session in the same process takes stick input at once.** `970b072` fixes a
      queued controller packet that was freed while still referenced — when a stream ended with
      one queued, or when the input queue hit its limit. The symptom was the next session's first
      controller event going into freed memory and stick motion lost until a button changed.
      End a stream while moving a stick, start another without leaving the app, and move the
      stick straight away. Check the dropbox for a native crash either way.
- [ ] **Mixed IME commits arrive in order.** UTF-8 text now travels on the keyboard channel
      (`4a95eb3`), so a commit like `café ok` — keystrokes and a text event interleaved by
      `TextKeyPlanner` — can no longer be reordered on the host. Sunshine also takes up to 32
      bytes per text packet now (`0405384`), so a long dictated commit should land faster.
      `TextKeyPlanner`'s 512-byte chunks and 15 ms spacing are unchanged and still hold.
- [ ] **Quitting still ends the session cleanly** with the host's termination reason in logcat.
      `41cedb8` narrows which ENet disconnects the control stream intercepts to ones addressed
      to our peer; a normal quit must still be recognised as one.

---

## 33. Launcher shortcuts and the TV channel run off the UI thread

AGP 9.5's Lint (`ThreadConstraint`) found `ShortcutManager` calls, which the platform annotates
`@WorkerThread`, reached from the UI thread: applying a host's cached app list, and the first
report `ComputerManagerService.startPolling()` delivers synchronously for every host. Other UI
thread callers — selecting a host, removing one, pinning a game — did the same without being
flagged. `ShortcutHelper` now does all shortcut and TV channel work on one background-priority
thread of its own. Nothing on the stream path changed; what can regress is the shortcuts
themselves, and a wrong thread hop fails silently, so these need looking at rather than assuming.

- [ ] **A host's shortcut appears** in the launcher after opening it, and its ranking rises
      with use.
- [ ] **Pinning a game** from the app grid's menu still shows the launcher's pin dialog, and the
      "unable to pin" toast still appears where pinning is unsupported.
- [ ] **Removing a host disables its shortcuts** with the "deleted" reason when tapped.
- [ ] **Newly pairing a host still asks to show its channel** on the Android TV home screen. The
      request is now posted back to the UI thread after the channel is created; a missing prompt
      would mean it never was.
- [ ] **No ANR or jank when opening the browse screen** with several paired hosts. That is the
      case the move was for; it was never measured before the change, so this is a check for
      regressions, not a claimed improvement.

---

## 34. moonlight-common-c `bf0fe07`, then `10f876b`, then `44e770a`

84 upstream commits past `41cedb8`, with enet `dc2b340` and nanors `5438d0e`. Builds for both ABIs
with no compiler warnings and passes the unit tests; not yet run on either box. Patches 0004 and
0005 were dropped because upstream now covers both (§16), and 0002 was re-cut for upstream's new
stats structures. Upstream also gained host pairing and key generation in C (`81cdfa0`,
`561f57a`), which this fork leaves out of the build: under Mbed TLS every pairing primitive is a
stub, so pairing stays in Java.

The JNI layer changed in three places, and the first check covers the riskiest of them.

- [ ] **moonlight-common-c still logs.** Upstream moved its logger out of the connection callbacks
      (`ec96ea0`), and an unset logger prints to stdout, which an Android app never sees. It is
      now installed from `MoonBridge.init()`. Clear `persist.log.tag` first (see CLAUDE.md), start
      a stream, and look for lines tagged `moonlight-common-c`, such as the RTSP handshake.
      Silence here, with the stream working, means the logger is not installed, and every other
      check in this file that greps for a common-c line becomes unreadable.
- [ ] **A stream starts on both boxes, against every host in use.** `cd0f2f6` refuses hosts older
      than GFE 3.22 / Sunshine 0.6 at connection start. Any host still in use should be far newer.
- [ ] **The decrypt-failure counters still read.** Overlay or end-of-stream summary: they should
      be present and zero. A missing row means the re-cut 0002 did not apply.
- [ ] **Loss recovery is no worse than §16.** `e64327c` changed how a keyframe that is already
      arriving satisfies a refresh request (`dropStatePending` now follows `decodingFrame`). Rerun
      §16's loss checks on both boxes, particularly "a loss during a keyframe is followed by
      `Waiting for IDR frame`".
- [ ] **No corruption after FEC recovers a packet** when the host sends smaller packets than were
      requested. Before `632b66f`, recovered packets were queued at the requested size and
      padded with zeros mid-frame. Symptom: brief blocking that clears on the next frame, under
      loss, on a host that caps its packet size.
- [ ] **Quitting ends the session cleanly** with the host's termination reason in logcat. This is
      §32's last item, now also covering ENet disconnects with short headers (`e80a786`).
- [ ] **A second stream in the same process starts cleanly.** `0b4a44d` resets the frame-drop
      count and the RTSP encryption sequence number between sessions; before it, a second session
      could start with the first one's values.
- [ ] Verify on **armeabi-v7a**. `e397ca7` fixes an out-of-bounds read reachable only on 32-bit,
      from a forged length in the new large control messages (`4853e70`, also in this range).

### Performance changes in this bump

Two upstream changes add work to paths that run often. Both were taken unchanged, because both fix
real races, and the estimated costs are well below anything this file's instruments can resolve.
They are recorded here so a regression found later is not blamed on something else.

**`e64327c`: a lock in the video depacketizer.** Taken once per video packet on the receive
thread: 10–15k times a second at 150 Mbit/s. The only other code that takes it is a keyframe
request (rare) and loss notification (the same thread), and it is released around
`submitDecodeUnit()`, so the decoder never runs under it. Uncontended, a bionic mutex lock and
unlock is on the order of tens of nanoseconds: a few microseconds per frame at most.

- [ ] **Measure `recv→enqueue` before and after.** §28's debug-build percentiles cover exactly
      this span. Compare p50 and p99 on the same host, resolution and scene as the §28 runs.
      Expect no visible change. A shift of more than a bucket is worth reporting upstream.

**`eac4c46`: the input and audio queues now wake their consumer on every item.** Previously this
only happened when the queue went from empty to non-empty. Bionic's `pthread_cond_signal` makes a
`futex` system call every time, so each extra wake costs about a microsecond. In steady state
nothing changes: an input event or audio packet normally arrives at an empty queue whose consumer
is waiting, which was signalled before too. The extra calls happen during bursts (a fast mouse,
two pads at once) and on the input packet free list, which is offered once per sent input packet
and usually has no waiter. Video did not use these queues when this was written. Since section 45 the
Homatics queues its frames for a decoder thread, one item per frame.

- [ ] **Input feel is unchanged**, with a 1000 Hz mouse and two pads at once. There is no
      instrument for input latency here; this is a feel check, and nothing is expected to change.

### Follow-up: `10f876b`

Two more upstream commits, taken before any of the above had run on a box, so the checks above
cover both pins at once. 0002 applies unchanged, since neither touches a file it patches, and the
JNI layer needs nothing.

- **`b6ad5ec`** drops two casts in `sendInputPacket()`, which runs once per input packet. The
  function already returns `int`, and the old code cast it to `ssize_t` and back, so no behaviour
  changes. The compiler may drop one sign extension on arm64.
- **`10f876b`** range-checks the three Sunshine SDP attributes read once at RTSP setup: the feature
  flags and the encryption flags the host supports and requests. A value that does not parse or
  does not fit in 32 bits used to become whatever `strtoul()` made of it, and on `armeabi-v7a`,
  where `long` is 32-bit, an oversized value saturated to `0xFFFFFFFF`, turning every flag on. It
  now counts as absent, and the caller's fallback of 0 applies. A well-formed Sunshine response
  parses exactly as before on both ABIs.

There is no separate box check. Sunshine sends these attributes as plain decimal, which parses
exactly as before, so §34's stream-start check covers both commits. common-c logs nothing about
the negotiated encryption, so a host sending a malformed value would show no symptom here beyond
its video and audio arriving unencrypted.

### Follow-up: `44e770a`

Thirteen more upstream commits, also taken before any of the above had run on a box, so the checks
above cover all three pins. Only one changes what this app does at runtime. The rest are warning
fixes, CI, pairing and server identity code that is a stub under Mbed TLS, and a nanors update
(`5c1685d`) to files this fork does not compile.

**`44e770a`: the wait for late audio now works.** When an audio block cannot be recovered and the
host has sent packets out of order before, common-c waits for stragglers before skipping ahead. The
limit added milliseconds to microseconds, so it was about 10 ms instead of 30 ms and had already
passed by the time the next block arrived. It can now hold audio for up to about 10 ms longer. A
link without loss, or one that never reorders packets, never waits.

- [ ] **Audio on a lossy link.** Stream over Wi-Fi far from the access point, or with loss and
      reordering added on the host's network. Expect the same number of dropouts or fewer. If sound
      falls behind the picture after a burst of loss, and stays behind, report it upstream.

### Follow-up: building less of it

common-c is still taken whole from upstream. What changed is which parts of it reach the APK,
using only build flags in `moonlight-core/Android.mk` and no source patch.

- **Hidden symbols.** moonlight-core now compiles with `-fvisibility=hidden`, so the 33 `JNIEXPORT`
  functions are its only exports. Before, the dynamic symbol table held 390 entries: the 33 JNI
  functions plus 357 internals, nearly all of them from common-c, enet and nanors, and the rest
  the glue's own `Bridge*` and `SDL_*` helpers. Every one was a GC root, so the release build's
  `--gc-sections` could drop none of them. Now it drops what Java cannot reach, including:
  - `LiTestClientConnectivity`
  - the pairing and key-generation stubs in `PlatformCrypto.c`
  - `LiPollNextVideoFrame`
  - input senders with no Java binding, such as `LiSendPenEvent`

  Stripped release `libmoonlight-core.so` shrank from 460,344 to 408,304 bytes on `arm64-v8a`
  (−11.3%) and from 344,124 to 308,424 on `armeabi-v7a` (−10.4%).
- **`enet/win32.c`** is no longer listed. It was already an empty object on Android.
- **Kept:** `ConnectionTester.c`, because the port-flag helpers behind the connection-failure
  dialog live there, and `FakeCallbacks.c`, which `LiStartConnection()` calls. The decoder thread
  was dead at runtime then, because both boxes used direct submit, and stayed only because removing
  it needs a source patch. Since section 45 the Homatics uses it.

**Latency.** Calls between common-c functions used to go through the PLT, because an exported
symbol can be interposed. Now they are direct branches, and the PLT holds only libc, liblog and
AAudio imports. That covers the per-packet receive path: `RtpvAddPacket`, the depacketizer and the
`Plt*` lock wrappers. The saving is a few instructions per call and was not measured. Nothing
moved onto a hot path, and nothing can get slower.

**What can break.** A JNI function that loses `JNIEXPORT` still compiles and links, and then fails
with `UnsatisfiedLinkError` on its first call. `JniExportsTest` parses both sides and fails on
that, on a native method with no C implementation, and on an exported function nothing declares.
It cannot prove that the shipped `.so` loads, which is what this check is for:

- [ ] **Every JNI path still resolves**, on either box (both ABIs share the JNI glue; the Homatics
      is the v7a build).
      - Start a stream: connection, decoder and AAudio setup.
      - Move the mouse and press keys and pad buttons: the input senders.
      - Type with the on-screen keyboard: UTF-8 text.
      - Open the overlay: stats and decrypt counters.
      - End the stream normally.
      - Then stream to a host with its firewall closing UDP 47998: the port-flag text in the
        failure dialog.

      Any missing export shows as a crash with `UnsatisfiedLinkError` in the dropbox (`dumpsys
      dropbox --print data_app_crash`).

---

## 35. Upstream app fixes: LED, early `onCreate()` exit, pairing name

Ported from upstream moonlight-android `51fc9c2b`, `28f26d2a` and `f7175201`.

- [ ] **A controller light bar still follows the game.** The update now catches the exception that
      system_server throws when the device has gone, which used to kill the app. A colour that
      stops changing would mean the update now fails silently. Look for
      `Failed to update LED for controller` in logcat; it appears at most once per device.
- [ ] **Unplug a DualSense while a game is changing its light bar.** The stream must carry on.
- [ ] **Pairing shows the model name on the host.** Pair a box; logcat shows
      `Pairing as device name: SHIELD_Android_TV` (or the Homatics model, spaces replaced by
      underscores). Check what the host's list of paired clients actually shows. Some Sunshine
      versions use the name typed next to the PIN instead, in which case this changes nothing
      visible. Either way, pairing must still succeed.
- [ ] Not reproducible on purpose, so not a checklist item: a key or joystick event arriving
      while `Game` is finishing because of an invalid app ID used to crash the app. It now passes
      the event to the platform.

---

## 36. NDK r30

The NDK moved from r29 (`29.0.14206865`, clang-r563880c) to r30 (`30.0.16248370`, clang-r574158c).
Both are Clang 21. r30's notes list miscompile and crash fixes, among them an ARM `-O3` hang, plus
better ARM dot-product codegen and sysroots up to API 37. They list no ABI, ndk-build, minimum-API
or default-flag changes. Both ABIs build clean with no warnings, the 16 KB `LOAD` alignment is
unchanged, and the unit tests are not affected. Not yet run on either box.

Release libraries, r29 → r30, in bytes:

| Library | `arm64-v8a` | `armeabi-v7a` |
|---|---:|---:|
| `libmoonlight-core.so` | 459,280 → 459,328 | 343,384 → 343,488 |
| `libxow-driver.so` | 524,424 → 385,536 | 374,652 → 283,852 |
| `libusb1.0.so` | 102,648 → 102,368 | 67,836 → 67,740 |

The APK went from 5,017,688 to 4,779,436 bytes. Almost all of that is `libxow-driver.so`: r30's
static libc++abi no longer links in `__cxa_demangle`, the C++ name demangler, so its `.text` fell
from 243 KB to 145 KB on arm64. Nothing in the driver calls it, and only the Xbox wireless dongle
and wired GIP pads load that library.

The ARMv8 crypto build from §20 is unchanged. `aesce.o` for `armeabi-v7a` holds 16 `aese.8` and
13 `aesmc.8` instructions under both r29 and r30, counted with `llvm-objdump -d` on the object
file. §20's figure of 54 was counted some other way, which is not recorded.

- [ ] **A stream starts and runs on both boxes.** All three native libraries are rebuilt by a newer
      compiler, so this is the basic check. Run §34's checklist at the same time if it is still
      open, since both changes land together.
- [ ] **Decode and network latency are no worse.** `libmoonlight-core.so` (depacketizer, FEC,
      AES-GCM) runs on the receive threads for every packet. Compare the end-of-stream summary
      against an r29 build on the same host and network, as CLAUDE.md describes, not the
      overlay.
- [ ] **The Xbox wireless dongle still pairs a controller and passes input** on whichever box it
      is used with. `libxow-driver.so` changed the most, and its C++ exception handling is what
      lost the demangler.

### Follow-up: xow driver visibility, and libusb linked in

`libxow-driver.so` exported its own classes and every libc++ symbol it pulled in: 907 symbols on
`arm64-v8a` and 1009 on `armeabi-v7a`. An exported symbol is a GC root, so the release
`--gc-sections` could drop none of them. The note that once sat in its `Android.mk`, that the
section flags changed nothing, was right about the bytes and wrong about the cause.

It now builds with `-fvisibility=hidden -fvisibility-inlines-hidden` and `--exclude-libs,ALL`, and
exports only `JNI_OnLoad`, which binds the twenty natives through `RegisterNatives`. libusb is linked
into it statically instead of shipping as `libusb1.0.so`. Upstream's own `libusb.mk` is still what
builds it, with `BUILD_SHARED_LIBRARY` pointed at a static rule for the length of the include, so
a libusb release needs nothing from this repository. The driver calls 22 of libusb's 104 API
functions, and the rest goes.

Release libraries, in bytes:

| | `arm64-v8a` | `armeabi-v7a` |
|---|---:|---:|
| `libxow-driver.so` before | 385,536 | 283,852 |
| `libusb1.0.so` before | 102,368 | 67,740 |
| Hiding symbols alone | 209,096 + 102,368 | 152,808 + 67,740 |
| libusb linked in (now) | 268,088 | 193,012 |

Overall, 488 KB of native code becomes 268 KB on `arm64-v8a` (−45%), and 352 KB becomes 193 KB on
`armeabi-v7a` (−45%).

**Latency.** Calls within the driver were PLT calls, and so were its calls into libusb, which take
one or more per USB transfer. All of them are now direct branches. That covers the per-packet
input path from the dongle and wired pads, and the pad-audio transfers. It saves a few
instructions per call and was not measured. Nothing is added to any path. Loading the driver now
opens one library instead of two, once, when its Java classes first load.

**What could break.** If `JNI_OnLoad` lost `JNIEXPORT`, the library would still load and register
nothing, and the first call into it would throw `UnsatisfiedLinkError`. `JniExportsTest` fails on
that. Exceptions do not cross a library boundary: the driver throws and catches its own, against
its own copy of libc++abi. libusb's Android log calls now resolve through the driver's own `-llog`.

- [ ] **The dongle and a wired GIP pad still work**, on either box. For each:
      - It connects and passes input.
      - It rumbles.
      - Headset audio still works as §10 describes, on a pad with a 3.5 mm jack.

      Then unplug the dongle mid-stream to exercise the driver's error paths. That must not crash
      the app; read crashes with `dumpsys dropbox --print data_app_crash`.
- [ ] **No `libusb1.0.so` in the installed APK** (`unzip -l` on the APK), and no dlopen failure
      in logcat when the first pad connects.

## 37. Mbed TLS 4.1 (TF-PSA-Crypto 1.1.2)

Stream crypto moved from Mbed TLS 3.6.8 to the 4.1 LTS line, because 3.6 stops getting fixes in
March 2027 and 4.1 is supported until March 2029. Mbed TLS 4 keeps its crypto in a repository of
its own, TF-PSA-Crypto, so the submodule is now that. 3.6.8 was never checked on either box, so the
checks below also cover what it changed.

`PlatformCrypto.c` calls the same PSA functions as before and every setting in
`moonlight_mbedtls_config.h` kept its purpose, though several changed name. What differs:

- **Entropy comes from `getrandom()`**, as it already did in 3.6.8. `/dev/urandom` is only the
  fallback for a kernel without that call. This is the code behind the frozen stream start on the
  Shield, so it is worth watching even though the call does not touch the blocking pool.
- **Spectre v1 hardening (CVE-2026-115493, CVE-2026-93833)**, also already in 3.6.8. In AES and GCM
  the masks sit in the software fallback, which neither box takes (§20). For CBC, setting the IV and
  each update gain a few masked compares.
- **Size:** `libmoonlight-core.so` shrank by 1,976 bytes on `arm64-v8a` and 1,488 on
  `armeabi-v7a`. `aesce.o` holds 16 `aese`, 13 `aesmc` and 7 polynomial multiplies on both ABIs.

Compared on an x86-64 PC through `PlatformCrypto.c`, 3.6.8 and 1.1.2 give identical output for
every packet size from 1 to 1,500 bytes in GCM and CBC. Both reject a changed tag or payload and
decrypt the next packet, and both came through repeated starts with five threads racing. Time per
video, audio and input packet matched to within 1%, with one heap allocation per packet in each.
**None of that exercised the ARMv8 instructions**, and nothing has run on either box.

- [ ] **A stream starts promptly and decrypts on both boxes.** Video, audio and input all work, and
      the decrypt-failure counters (§34) read zero in the overlay and the end-of-stream summary.
      Run the §5 log check too, since broken audio is silent.
- [ ] **Ten or so stream starts in a row on the Shield**, with none stuck on the spinner and none
      missing sound. This covers both the entropy source and the key slot locking (§5).
- [ ] **No change in network or decode latency** against a build with 3.6.8, from the end-of-stream
      summary on the same host and network. Expect none.

## 38. Deprecated API clean-up

The Java build now fails on any deprecation warning (`-Xlint:deprecation -Werror`). Getting to
zero took four kinds of change, and three of them need checking on the boxes:

- **Deleted phone-only code.** Checks that are always true on a television went, along with what
  they guarded: the non-TV refresh-rate branch in `Game`, `FLAG_FULLSCREEN`, the display-cutout
  "Native Full-Screen" resolution in the settings, and the `FLAG_TRANSLUCENT_NAVIGATION` toggle in
  `UiHelper`. All of it relies on both boxes reporting `android.hardware.type.television`, which
  the Android TV CDD requires.
- **Old calls kept on purpose, behind a narrow suppression.** Each one either has no replacement
  on the Shield (API 30) or has one that has not been tried on the Homatics (API 34). The comment
  at each site points here.
- **`SpinnerDialog` rebuilt** on `AlertDialog` with a framework `ProgressBar`, because
  `ProgressDialog` is deprecated. This is the "Connecting..." dialog and the other blocking
  progress dialogs.
- **Settings opened by file name.** `PreferenceManager.getDefaultSharedPreferences()` is replaced
  by `PreferenceConfiguration.sharedPreferences()`, which opens the same
  `<package>_preferences` file by name. A unit test pins the name, and an upgrade install should
  show it is the same file.

Nothing on a per-frame path changed. The key-frame flag in the submit path is the same constant
under its current name. Not yet run on either box.

- [ ] **Both boxes report the television feature.**
      `adb shell pm list features | grep -E 'television|leanback'` lists
      `android.hardware.type.television` on each. If either box lacks it, the deleted branches
      were live there and the commit that removed them has to be revisited.
- [ ] **Settings survive an upgrade.** Install over the previous build without uninstalling. Every
      setting reads as before, so the file opened by name is the one the old call opened.
- [ ] **The settings lists are unchanged.** The resolution list offers native modes only above
      4K, as before, under the "Native" label. The HDR toggle appears exactly where it did: on the
      Homatics and the Shield with an HDR10 display attached, and not without one.
- [ ] **HDR streams as before** on an HDR10 display, on both boxes. `HdrSupport` still reads
      `HdrCapabilities.getSupportedHdrTypes()`, deprecated in API 34. On the Homatics, compare it
      with what the current mode reports (`Display.Mode.getSupportedHdrTypes()`, or per-mode HDR
      types in `adb shell dumpsys display` if it lists them). If the two agree for every mode the
      box offers, the Homatics can move to the per-mode call. If they differ, record how.
- [ ] **Wi-Fi locks during a stream, if streaming over Wi-Fi.** `adb shell dumpsys wifi` while
      streaming shows what is held. The app takes both `WIFI_MODE_FULL_HIGH_PERF` (deprecated in
      API 34) and `WIFI_MODE_FULL_LOW_LATENCY`. On the Homatics the first should show up as a
      second low-latency lock. On the Shield it is its own lock. The open question is whether the
      Shield's Wi-Fi honours the low-latency lock alone. To settle it, A/B a build without the
      high-perf lock on the same host and network, using the end-of-stream network latency and
      the jitter it reports, not the overlay. Remove the lock only if the Shield shows no
      difference.
- [ ] **Soft keyboard text with no keycode reaches the host on the Homatics.** During a stream,
      type an emoji or an accented character from the on-screen keyboard. The deprecated
      `ACTION_MULTIPLE` path in `Game.handleKeyMultiple()` stays until something shows Android 14
      keyboards no longer send it. A temporary log line in that method settles which path the
      text took. If it never fires on either box with the keyboards in use, the method can go.
- [ ] **Rumble feels the same** on both boxes with an Android-enumerated pad. The vibrator calls
      moved into helpers, but the calls themselves did not change, so any difference is a
      regression. Pads driven over USB by this app do not use them.
- [ ] **USB pads attach.** Plug in a pad that `UsbDriverService` drives (§2, §4). It asks for
      permission, is claimed, and is released on unplug. The device now comes out of the intent
      through one helper instead of three call sites.
- [ ] **The progress dialog looks right on a television.** Connect to a host. The spinner sits to
      the left of the message, the dialog's padding matches the other dialogs, nothing falls in
      the overscan border, the message updates as the connection advances, and Back cancels.
- [ ] **Bars stay hidden and layouts unchanged.** Browse and the stream look as they did, with no
      system bar flash on entering or leaving a stream. `FLAG_FULLSCREEN` and
      `FLAG_TRANSLUCENT_NAVIGATION` are gone, and the three `setDecorFitsSystemWindows(false)`
      calls go through one helper.

## 39. A failed app launch always ends in a dialog

Before this change, a launch the host refused without an HTTP error code could never be reported.
That covers this client not being paired, the app missing from the host's list, a session started
by another device, and a plain "Failed to launch application". `Game.stageFailed()` answered
"retry" to every failure with error code 0 and showed nothing. After five attempts `NvConnection`
gave up without a callback. The user saw one toast per attempt and then a spinner stuck on
"Waiting for the host to be ready…".

The retry decision now lives in `LaunchRetry`, which reports exactly one final failure whenever it
stops. A unit test pins that. Failures where the host named a reason (not paired, HEVC or AV1
needed above 4K, app not in the list, HTTP 470/525/599 for a session that is not ours or is
minimised, a malformed server version) now fail on the first attempt. Only a bare refusal to
launch, resume or quit, and IO or parse errors, are retried: up to five attempts two seconds
apart, as before. A host-specific HTTP error is still not retried. `stageFailed()` always shows the
dialog now, with the error code left out when there is none. The reason arrives as a toast just
before the dialog, once instead of once per attempt.

Each retry is logged as `Launch attempt N of 5 failed, retrying: …`, and the final failure as
`Launch failed on attempt N of 5`. On the Homatics, clear `persist.log.tag` first (CLAUDE.md,
*Profiling*). Not yet run on either box.

- [ ] **The wake-up case still recovers.** Put the host to sleep, wake it, and start an app from
      the box straight away. The spinner should show "Waiting for the host to be ready…" and the
      stream should then start. The log shows which failure the waking host produces. If it is
      one of the reasons now classed as definitive, that class is wrong for this host, and
      `startApp()` needs to return it as retryable instead.
- [ ] **An unpaired client fails at once.** Unpair from the host's side (Sunshine's web UI), then
      start an app from the box. Expect one "Device not paired" toast and the failure dialog
      within a second or two. Before the fix this was five toasts over about ten seconds and then
      a spinner that never cleared.
- [ ] **Exhausted retries end in the dialog.** Stop Sunshine on a host the box still sees as
      online, then start an app. Expect five attempts over eight seconds or more (each also waits for its connection to time out), then the dialog
      naming TCP 47984 and 47989.

---

## 40. Controller arrival before the stream is up

Not yet run on either box. `ArrivalRetryTest` covers the decision: retried until the host takes it,
logged once on deferral and once on success. Whether the host then builds the right pad is what
needs a box. A controller is assigned a number on its first input, and the USB driver service starts
from `Game.onCreate()` — so a Pro Controller that is already plugged in, reporting ~120 times a
second, used to send its arrival while the input stream did not exist yet.
`LiSendControllerArrivalEvent()` returned -2, nothing retried it, and the host made a default pad
for the whole session. That would explain §2's gyro items never being ticked: the host never learned
the pad had a gyro. Found independently by two forks (Axixi2233, moonlight-vplus); the fix retries
from the input path so the arrival still precedes the first gamepad packet the host accepts.

- [ ] `adb shell setprop persist.log.tag '""'` first on the Homatics; restore it afterwards.
- [ ] **Pro Controller plugged in before launching the stream:** logcat shows
      `Controller 0 arrival deferred until the host can take it`, then
      `Controller 0 arrival sent after retry` once the stream is up. Neither line repeats.
- [ ] **The host sees a Nintendo pad, not an Xbox 360 one** (Sunshine's log names the type it
      created), and §2's gyro and accelerometer items now pass.
- [ ] **Plugged in after the stream started:** neither line appears — the first arrival goes
      straight through, as before.
- [ ] An Android-enumerated pad touched while the connection spinner is up behaves the same way
      as the USB case, and its battery level reaches the host after the retry.

---

## 41. Controller batteries in the game menu

While any level of the in-game menu is up, a small end-aligned line along the bottom of the screen
lists every controller's battery, one entry per host player number:
`Controller 1: 75%  ·  Controller 2: 50%, charging  ·  Controller 3: wired`. "wired" is a GIP pad
running off its cable with no battery pack. It reports `NOT_CHARGING` and no percentage, and the
cable is the only thing that tells us. The store behind it is `ControllerBatteries`. The menu keeps
it shown across submenus with a `DialogChain` token and hides it when its last dialog closes. The
pad-audio submenu now names pads by the same host player numbers.

The GIP percentages are the spec's four levels mapped as `GipController.updateBattery()` always
has: full 100, medium 50, low 25, critical 10. Shield and Bluetooth pads report real percentages.

Also fixed on the way: a USB pad's battery now waits until the host knows the pad. A GIP pad's
first status packet usually arrives before its first input report, which is what assigns its player
number, so that first report used to reach the host as player 0. A pad numbered before the stream
is up also has its arrival retried (section 40), and a battery event sent in that window failed
just as the arrival did. The driver reports only changes, so the host then heard nothing until the
level moved. The reading is now held on the context and sent right after the arrival goes out, the
way the Android-enumerated path already started its battery monitor there.
`ArrivalRetry.hostKnows()` is the test for it.

Nothing here is on a per-frame path. Battery writes happen at battery-change frequency on the
driver threads. The label's text is built on the UI thread once per menu level. The stream keeps
decoding behind the menu, so this is not free time, but it is a handful of string lookups on a
thread the decoder does not use. The label is a view in the activity's own window rather than a
new window, and the menu's dialog is already a layer over the video for as long as the label is up.

- [ ] **The label is legible under the dim.** Open the menu with two pads in different states.
      The dialog dims everything behind it at the theme's default 60%. The text uses the primary
      colour rather than the secondary one the settings version label uses, for exactly this
      reason. If it is still too faint from the sofa, that is a colour change, not a dim change.
- [ ] **Several controllers, in player order.** Both pads listed, numbered as the host numbers
      them. The pad-audio submenu now uses the same numbers. It used to count pads by their
      position in the driver's list, which disagreed whenever the Shield controller or a
      Bluetooth pad held a slot. With the Shield controller as player 1, a GIP pad should read
      "Controller 2" in both places. A paired pad nobody has touched reads "Unused controller" in
      the audio menu until it sends input, and is absent from the label. With multi-controller
      off the audio menu keeps positional numbers, since every pad is player 0 there.
- [ ] **The label survives the menu's own navigation.** Open Controllers, then Back: the label
      stays. Cancel, or Back at the root: the label goes. Choose Disconnect: the label goes.
- [ ] **A pad that unplugs mid-menu is gone on the next open.** Its number is released, which
      clears its slot.
- [ ] **The box's remote never shows as a controller.** With a pad as player 1, press the remote's
      D-pad in the stream, wait a few seconds and open the menu: "Controller 1" still shows the
      pad's level. A remote is numbered 0 like any device without sticks, so its battery used to
      replace player 1's. With only the remote in use there is no label at all. This matters only
      on a box that reports a battery for its remote, which has not been checked on either one.
- [ ] **A battery-less cabled pad reads "wired".** Needs a pad with the pack removed, on the
      wired GIP path (`wiredPadAudio` on).
- [ ] **A pad touched before the stream is up shows its battery.** Wake a GIP pad on the
      connection spinner, as in section 40. Once the stream is up, the label lists it without the
      battery having to move, under its own player number. Cabled on the wired GIP path, it shows
      within a couple of seconds of being claimed.

---

## 42. The native parameter set buffer no longer grows

Picture data stopped using the bridge's Java `byte[]` in section 15, but the array still grew to the
size of the largest frame. Each time a frame set a new size record, the receive thread allocated
and zeroed a new array, and the old one stayed in memory until the stream ended, because a native
thread's local references are only freed when it detaches. The array now stays at 32 KB. Parameter
sets are all that use it, and each fits in one RTP packet.

This removes one JNI call per frame and those allocations. The saving was not measured.

- [ ] **H.264 and HEVC still start and recover**, on both boxes. Parameter sets reach the decoder at
      stream start and with every IDR frame, so force some by dropping packets as in section 16. AV1
      never uses this buffer.
- [ ] **The Java heap stays flat.** Compare `dumpsys meminfo <package>` a minute into a stream and
      again after ten minutes with some high-motion scenes.

---

## 43. H.264 headers are rewritten natively

mini-sps-patcher replaced jcodec for the H.264 SPS workarounds, following upstream `a4295e96`. It is
meant to make the same edits as before, including the two upstream no longer makes on Android 8 and
later: the level (section 25) and clearing constraint flags 4 and 5. HEVC and AV1 never reach it.

Set the video codec to H.264 for these. The end-of-stream summary shows which decoder was used.

- [ ] **H.264 plays on both boxes**, at 1080p60 and at the box's highest resolution. A wrong header
      shows as a black screen, a corrupt picture or a decoder exception.
- [ ] **No `Failed to patch H.264 SPS` in the log.** The stream may still play with the header
      unmodified, but with more latency on the Shield.
- [ ] **Decoder latency is no higher than before**, comparing end-of-stream summaries from the
      previous build and this one. The buffering limits in this header are what keep it low.
- [ ] **It survives a new header mid-stream.** Force IDR frames by dropping packets as in section 16.

---

## 44. Eight commits from the September latency audit

Picked from `perf/audit-batch-3` onto main. They build and the unit tests pass; **nothing in this
section has been checked on a device**. Section 46 has the audit's other commits.

### AAudio when AudioTrack is denied the fast path — Homatics, then the Shield

`AndroidAudioRenderer` reports whether the platform granted `PERFORMANCE_MODE_LOW_LATENCY`, and
`LowLatencyAudioRenderer` releases a track that did not get it and opens AAudio instead, keeping
the deep-buffer track only if AAudio will not open. The setting still puts AAudio first. Section 3
measured the two paths; this makes its finding the rule.

- [ ] **Homatics, setting off:** `Audio track configuration` in logcat ends in `performance mode 0`
      and is followed by `AudioTrack was denied the fast path; trying AAudio` and `Using native
      AAudio renderer`. Sound is audibly closer to the picture than before.
- [ ] **Homatics: section 3's route change check, before anything else here.** Unplug and replug
      HDMI, and change the HDMI mode, mid-stream. This box now takes the AAudio path with no
      setting to turn it off, so if native recovery fails the sound is gone until the next stream.
- [ ] **Shield, setting off:** the same line ends in `performance mode 1`, no AAudio line follows,
      and nothing about the sound has changed.
- [ ] **Pad audio off again** (section 10): sound returns to the TV through the same choice.

### ADPF covers the submit thread and the whole frame — Homatics

The session is created on the submit thread at the first IDR, covers that thread, the one that receives
the video, the renderer and in balanced pacing the Choreographer thread, and is told the time from `startPicData()` to
`releaseOutputBuffer()`. Before, it covered one thread and was told a few hundred microseconds
against a 16.7 ms target.

- [ ] `Created ADPF hint session` in logcat says `for 3 threads`, or 4 in balanced pacing, once per
      stream. One less means that the receive thread was not found by its name.
- [ ] **Whether the box acts on it.** Sample
      `adb shell cat /sys/devices/system/cpu/cpufreq/policy*/scaling_cur_freq` a few times during a
      stream, before and after. If nothing differs, note it here: the change then costs a clock
      read and a volatile write per frame for nothing on that box.
- [ ] **Heat.** The time reported now includes the decoder's, so a decoder slower than one frame
      interval tells the governor that every frame is late. Compare
      `adb shell dumpsys thermalservice` after an hour, before and after.
- [ ] Section 28's percentiles.
- [ ] **Twenty stream start and stop cycles without a crash.** The session is now closed by the
      thread that reports to it, which removes a race the old close on the UI thread had.

### Pad reader threads at `THREAD_PRIORITY_DISPLAY` — any driven pad

- [ ] **They moved.** `adb shell ps -T -l -p $(adb shell pidof com.limelight.unofficial)` during a
      stream: the pad's reader thread shows `NI` -4 and the renderer -8.
- [ ] No new stutter in the picture with the pad in constant use.

### Xbox pad reader: one buffer for the life of the thread — a cabled Xbox One and a 360 pad

- [ ] Every button, trigger and stick reaches the host, and nothing sticks after twenty fast
      presses.
- [ ] Unplug and replug mid-stream: the pad comes back with nothing held.

### Key-up hold only for keys the pad code handles — both boxes, bundled remote

- [ ] Volume, Home and Back on the remote behave as before during a stream.
- [ ] A short tap on a pad's face button still registers in a game that polls once per frame.

### Launcher shortcut written once per session — either box

- [ ] Remove a host and add it back without leaving the app: its launcher shortcut works again.
      Section 33's shortcut checks still hold.

### `profileable`

- [ ] `simpleperf record -p $(adb shell pidof com.limelight.unofficial)` attaches to the release
      build. Section 15.6 was waiting for this.

---

## 45. Fixes from comparing other Moonlight forks

Changes for gaps found by reading other forks, one heading each. Run `./gradlew clean` before the
first build with them: several change native flags or C code.

**Checked so far: three short streams on the Shield, 2027-01-01**, debug build of `453589bd`, from
Turk-PC at 3840x2160x60, one in SDR and then two in HDR. What they showed is noted under the items
below. An item is ticked only when all of it is done, on every box it names. Nothing has been checked
on the Homatics.

### Unbuffered input reaches the window — the Shield

`Game` asked for unbuffered input in `onCreate()`. Android 11 drops a request made before the window
is attached, so on the Shield stick and mouse moves were still delivered once per display frame: up
to 16.7 ms late at 60 Hz, about 8 ms on average. That is arithmetic, not a measurement. The request
is now made in `onAttachedToWindow()`. Run against the framework code of both versions under
Robolectric (outside this repository), the old order left the window's setting at `0` on API 30 and
`1f` on API 34; the new one gives `1f` on both.

- [ ] **The setting is there.** During a stream:
      `adb shell dumpsys activity top | grep mUnbufferedInputSource`. `1f` is right. `0` means
      Android holds the events back until the next frame. Run it on the build before this one too,
      where the Shield should say `0`. *(Shield, 2027-01-01: `1f`. The build before was not checked.)*
- [ ] **It can be felt, or not.** The manifest also sets NVIDIA's `com.nvidia.immediateInput`, and
      nobody has checked whether that was already doing this job. Compare camera panning on a stick
      and with a mouse, old build against new.
- [ ] **More packets do no harm.** Moves are no longer merged into one per frame, so a pad or mouse
      that reports at 1000 Hz now sends that many. Watch for new stutter while moving a fast mouse.
- [ ] The Homatics is unchanged: `1f` before and after.

### Decoder failures — both boxes, the Homatics first

Four changes. A buffer is no longer handed out, or waited for, while a recovery is pending. A decoder
that takes frames and returns none for half a second leads to a request for an IDR frame, then again
after 1, 2 and 4 seconds for as long as it stays silent. If the decoder cannot be configured on the
surface any more, the stream ends with a dialog instead of a frozen picture. None of them does
anything on a healthy stream except compare a few numbers per frame.

- [ ] **No false alarms.** After an hour of ordinary streaming the summary's `Decoder stalls:` reads
      `0` on both boxes, and `Decoder has stopped returning frames` is not in the log. Include a still
      desktop for a few minutes, a stream started with a display mode switch, and a locked 30 fps
      game. A count above zero with a smooth picture means the detector is wrong, not the decoder.
      *(Shield, 2027-01-01: `0` in two streams of one to two minutes. The hour is still to do.)*
- [ ] **HDR toggles recover at once.** Section 15.3's twenty toggles. Before, the decode thread could
      sit out its 5-second limit while the renderer waited for it. No freeze should last longer than
      about half a second, and the worst wait in the summary's `Input dequeues over 20 ms:` should not
      reach thousands of milliseconds.
- [ ] **Leaving still looks like leaving.** Press Home, press Back, and turn the TV off mid-stream,
      ten times in all. `The video decoder on this device stopped working` must not appear: losing
      the surface is the normal case here, not a fault.
- [ ] **Leaving during a recovery does not hang.** Toggle HDR on the host and press Back at the same
      moment, twenty times. The app must return to the host's page each time. A request for a recovery
      could slip in after the stream had begun to stop, and wait for threads that had already ended.
- [ ] **HEVC on the Homatics, as an experiment.** Make `isKnownBrokenHevcDecoder()` return false in a
      local build and stream HEVC until the picture freezes. If it comes back within a second and
      `Decoder stalls:` counts it, an IDR frame is enough on this box too, and refusing HEVC there can
      be reconsidered. If the log repeats the request and the picture stays frozen, it is not, and the
      refusal is right. Record how often it froze per hour either way.

### Debug builds no longer run common-c's FEC self-test — both boxes

Run `./gradlew clean` before the first debug build with this change. `ndk-build` recompiles a file
when its source changes, not when a flag in `Android.mk` does, so an existing checkout keeps linking
the old objects, self-test included. That happened while checking this change.

- [ ] **Re-record section 28's table**, overlay off, on the scene and host it used. Receive-to-enqueue
      should drop on a stream with FEC; end-to-end should drop by the same amount.
- [ ] `Actual receive buffer size` no longer appears in a debug build's log at stream start. It came
      from the same switch, so its absence shows that the new build is the one running.

### The 32-bit native code is built for speed — the Homatics

The NDK compiles 32-bit release code for minimum size unless told otherwise, and nothing here told it
otherwise. All of moonlight-core and the xow driver was affected, on this box only.

- [ ] **Measure it.** Compare the submit thread's CPU time per byte received, old build against new,
      with section 15.6's paired schedstat runs. Section 20's AES-GCM figures were taken with the old
      flags, so re-record those too. No difference is a valid result: the busiest
      Reed-Solomon loops are NEON intrinsics, which the flag hardly changes, and Opus is prebuilt.
- [ ] Ten minutes of streaming with sound and a pad on the Xbox adapter, since every native library
      was recompiled.

### Gyro and touchpad moves survive jitter — both boxes, on Wi-Fi

ENet used to discard a share of the unreliable input packets whenever its acknowledgements slowed
down. Those are controller motion, controller touchpad moves and touch moves; sticks and buttons are
sent reliably and could only be delayed. `patches/moonlight-common-c/0003` turns that off.

- [ ] **Gyro aiming stays smooth** on 5 GHz Wi-Fi while another device downloads, moving the stick at
      the same time, with a pad whose gyro reaches the host: a USB Switch Pro on either box, or a
      DualSense over Bluetooth on the Homatics. The old build should stutter now and then. If it does
      not, there was nothing to fix on this network. On Ethernet expect no difference.

### A busy decoder no longer blocks the network — both boxes

After each frame the submit thread fetches the buffer for the next one. If the decoder had none free
it waited, for up to 5 seconds. With direct submit that is the thread reading video packets. It now
asks once and moves on, and the next frame waits for the buffer when it arrives.

- [ ] **How often it matters.** Read `Input buffer not ready ahead of the frame:` in the summary after
      ten minutes of 4K60 at the highest bitrate in use. `0` or close to it means the decoder always
      had a buffer and this change does nothing on that box. A large number next to fewer
      `Frame losses` than before is the improvement. *(Shield, 2027-01-01: 7 of 4,810 frames in SDR
      and 1 of 4,282 in HDR, no losses. In the SDR stream four dequeues took 20 to 151 ms, all in its
      first moments; `Input dequeues over 20 ms:` has counted those since. Both streams were far
      shorter than ten minutes.)*
- [ ] **The wait does not just move.** Where the count is high, the next frame waits for the buffer
      itself. `Enqueue to decoder` in a debug build's summary has that wait, and so has `End to end`.

### A frame larger than the decoder's input buffer — both boxes

Such a frame used to crash the app. The decoder is now restarted with a larger buffer and the host is
asked for a new keyframe. The Shield's buffer turned out to be far larger than any frame seen so far;
the Homatics' is not known. This may never have been reachable.

- [ ] **Read `Largest frame / input buffer:`** in the summary on both boxes, once at 1080p and once at
      4K, each at the highest bitrate in use. Write the numbers down here. If the buffer is several
      times the largest frame, there is nothing more to do. *(Shield, 4K HEVC, 2027-01-01: 83,928 /
      7,776,000 bytes in SDR, and 70,168 / 7,776,000 in HDR at 35 Mbps. Still to do there: 1080p, and
      4K at the highest bitrate with a busy picture.)*
- [ ] **Force it.** In a local build start with `requestedInputSize = 100_000`, which any 4K keyframe
      exceeds if the codec honours it. `does not fit the decoder's` should appear once, followed by
      `Codec recovery attempt: 1`, and the picture should come back within a second. If the codec
      ignores the small size, the line never appears and this cannot be forced on that box.

### Frames reach the Homatics' decoder from a thread of their own — the Homatics

Both boxes used direct submit: the thread that reads the video socket also hands frames to the decoder.
Another project measured this on a Box R 4K Plus, which has the same chip, with AV1 at 1440p and
60 Mbps over Wi-Fi, 75 seconds each. With direct submit it lost 63 frames for good and the kernel
dropped about 650 packets a minute; without, 0 or 1 frame and no packets. Their build had other patches
as well, and the added delay was not measured. Direct submit is now off for `c2.amlogic` decoders. The
Shield keeps it.

- [ ] **Compare lost frames**, the build before this against this one, at the highest bitrate in use,
      over Wi-Fi and Ethernet, three runs each. Take `Frame losses:` from the summary, and
      `RcvbufErrors` from `adb shell cat /proc/net/snmp | grep Udp:` before and after each run.
- [ ] **Compare delay.** `Enqueue to decoder` in a debug build's summary is the whole cost of this
      change. A frame now changes threads once more, which should be well under a millisecond at p50.
      A high p99 means that frames queue up behind a busy decoder. `End to end` includes it, and is the
      number to compare between the two ways: switch by emptying `DirectSubmit.TOO_SLOW_PREFIXES`, not
      by going back to an older build, whose `End to end` leaves this part out. **If direct submit is
      faster and loses nothing on this network, go back to it:** delete the entry for good.
- [ ] `Video decode unit queue overflow` is not in the log. It means the decoder fell 15 frames behind.
- [ ] `Direct submit: false` in the summary here, `true` on the Shield. *(Shield, 2027-01-01: `true`.)*

### No decoder restart at the start of an HDR stream — both boxes

Every HDR stream lost 4 to 5 frames in its first tenth of a second (section 28), because the host's
HDR metadata arrives after the decoder has started and only a restart can apply it. The metadata of
each host is now remembered and the decoder starts with it.

The other way out was to skip the metadata on a decoder that reads it from the video itself. That was
`perf/hdr-inband-metadata` (`eb928c04`), deleted unmerged on 2027-01-01. It took a decoder that
publishes `hdr-static-info` without having been given it as proof. The Shield's decoder does that in an
SDR stream too, so there it proves nothing, and the rule would have withheld the metadata on no
evidence. Whether that decoder reads the metadata from the video is still unknown. What is done here
does not depend on it: the decoder is still given the metadata, only earlier.

- [ ] **Second stream from the same host, HDR on.** The summary should read
      `HDR metadata: remembered, restarts 0`, `Codec recovery attempt` should not be in the log, and
      `Frame losses` should be 0 at the start. The first stream still shows
      `not remembered, restarts 1`. *(Shield, 2027-01-01: passed. The second stream read `remembered,
      restarts 0`, with no recovery in the log and 0 of 4,282 frames lost. The first logged `Codec
      recovery attempt: 1`; its summary had already left the log buffer.)*
- [ ] **The TV enters HDR** in that second stream, and the picture looks the same as in the first.
      *(Shield, 2027-01-01: the TV showed HDR. The two pictures were not compared.)*
- [ ] **HDR switched off on the host between two streams.** One restart, a correct SDR picture, and
      `not remembered` in the stream after that.
- [ ] **A different display on the host**, or a virtual one of another brightness: one restart, then none
      in the next stream.

### Four keys that arrived wrong — both boxes, any USB or Bluetooth keyboard

Numpad Enter was sent as text, which games do not see. The extra key of ISO keyboards, next to the left
Shift, was sent as the backslash key. Print Screen was sent with a code Windows does not use for it.

- [ ] **Numpad Enter** works in a game, and types a new line in a text editor.
- [ ] **The ISO key**, with the matching layout on the host: `\` and `|` on a British one, `<` and `>` on
      a German one. The key next to Enter still types what it did.
- [ ] **Print Screen** takes a screenshot on the host. Android may keep this key for itself.
- [ ] **The Menu key** still opens a context menu.

### Emoji typed on the soft keyboard — both boxes

Java's own variant of UTF-8 went to the host, which writes an emoji as two halves the host cannot
decode. Everything else is the same in both.

- [ ] **Type an emoji** in a text editor on the host. It arrives as itself, also between ordinary letters.

### Sticks skip the soft keyboard's process — both boxes, pads Android drives

The stream's window can receive text, and Android sends stick and captured mouse events of such a window
through the keyboard's process before the app gets them. Buttons and keys were already taken earlier.
The window now takes part only while the keyboard is open or opening. Another project measured 1.3 ms
before and 0.7 ms after on an Android 14 tablet. Nothing has been measured on either box.

- [ ] **The keyboard opens** from the menu and from the three-finger tap, within about half a second, ten
      times in a row, also right after closing it.
- [ ] **Typing works as before**: text arrives, the preview shows it, the d-pad moves around the keys, and
      Back closes the keyboard and not the stream.
- [ ] **After closing it**, sticks and buttons reach the game at once.
- [ ] **Typing from a phone's remote app.** Without the keyboard open on the TV, the phone has no text
      field to type into any more. Open it from the menu first.
- [ ] **If the keyboard does not open**, delete `FLAG_ALT_FOCUSABLE_IM` in `Game.onCreate()` and in
      `softKeyboardStep`. Nothing else depends on it.

### Controller state that went wrong when something else changed — both boxes

- [ ] **Hold a stick and open the stream menu** with the other hand's Start. The character stops while the
      menu is open. Before, it kept running. Pads Android drives; USB-driven ones are below.
- [ ] **Unplug or switch off a second device** while player 1 holds something: a TV remote whose D-pad was
      used, or a second pad with multi-controller off. Player 1 keeps what is held.
- [ ] **Rumble** reaches only the pad it is for, also when another pad is on but has not been used yet.
- [ ] **D-pad and triggers of a pad that sends them as keys**: hold a direction and move a stick. The
      direction stays held.
- [ ] **Quit combo** (Start, Back, LB and RB) held for more than a second ends the stream without the menu
      showing first.
- [ ] **Mouse mode**: turn it off while holding A. The left button is released on the host.
- [ ] **A keyboard with a stick or a media dial** does not take a player's place, if you have one.

### A pad used as a mouse moves smoothly — both boxes

The pointer moved 20 times a second and dropped anything below a pixel per step. It now moves about once
per frame, at the same speed, and slow movements add up.

- [ ] **Mouse mode** from the stream menu: the pointer glides, a light push moves it slowly and steadily,
      and scrolling with the other stick is as fast as before.

### The TV remote does not become player 1 — both boxes

The host keeps the first type it is told for a player. If the remote's D-pad was pressed before the pad
was used, player 1 was a plain pad for the whole stream, without motion or trigger rumble. Attached pads
now come first, and a single pad is announced when the stream starts instead of with its first input.

- [ ] **Press the remote's D-pad first**, then use the pad. The host log (Sunshine) shows the pad's real
      type for controller 0, and rumble works. Afterwards the remote's D-pad still moves player 1.
- [ ] **One pad, not touched**: the host shows a controller as soon as the stream starts.
- [ ] **Two pads**: neither is announced at the start, and the one used first is player 1. If a TV
      remote is used before either, both are numbered then, in the order Android lists them.
- [ ] **Two pads with "Automatic gamepad presence detection" off.** Hold a trigger on one and switch the
      other on. The trigger stays held in the game.
- [ ] **Switch a pad on during a stream.** The host shows it after about two seconds without touching it,
      once, and not twice for a pad on a cable that our driver takes over.
- [ ] **Remote only, no pad on**: pressing its D-pad does not make a controller appear and vanish on the
      host.

### Wireless pads whose receiver is also a keyboard — both boxes

A USB pad is left to Android if Android has an input device with the same IDs. Some 2.4 GHz receivers,
such as 8BitDo's in Xbox mode, also have a keyboard or mouse with those IDs, and then nobody drove the
pad. Only a gamepad counts now.

- [ ] **Such a receiver**, if you have one: the pad works in a stream after the USB permission is given.
- [ ] **Pads Android already drives on a cable** are still left to it, with the USB override setting off.
      `Counting UsbDevice` in the log should not name them.

### Xbox pads that send nothing, or a held guide button — both boxes

Only for pads our own driver takes. Xbox 360 type pads now get the start-up request that Windows sends,
and Xbox One type pads the LED and "authentication done" packets and a command that turns their audio
interface off, all as in Linux's xpad driver.

- [ ] **Each Xbox type pad you have**, on a cable with the USB override setting on: every button, the guide
      button and rumble work as before, and `Initialization transfer failed` is not in the log.

### A USB pad comes back after a failed transfer — both boxes

One failed read made our Xbox and Switch Pro drivers give the pad up until it was unplugged or the next
stream. It is now claimed again after a second if it is still plugged in, at most five times a minute.

- [ ] **Unplug and replug a driven pad** mid-stream, ten times, also quickly. It works each time, as the
      same player, and `Claiming USB pad again` is not in the log.
- [ ] **Leave a stream within a second of plugging a pad in.** The pad then works on the Android home
      screen. It used to be possible to claim it after the stream had ended.
- [ ] **A loose cable or a hub that resets**, if you can provoke one: `Claiming USB pad again after a
      failure` appears and the pad works again.
- [ ] A cabled pad on the GIP driver (the pad audio setting) is not covered: its native reader reports
      no failure.

### The stream menu with a pad on our USB driver — both boxes

Pads on the Xbox adapter, on a cable with our driver, and Switch Pro pads on USB could not open the
stream menu, and went on playing the game while it was open. Holding Start now opens it, as for other
pads. In the menu the D-pad or left stick moves, A chooses and B goes back.

- [ ] **Hold Start for a second and let go.** The menu opens. Every submenu can be reached, used and left
      with the pad.
- [ ] **Choose a row with A, then leave the menu with B.** Neither press reaches the game.
- [ ] **Hold a stick, open the menu with the TV remote.** The character stops, and moves again after the
      menu has closed and the stick has been moved.
- [ ] **Move a mouse over the menu first**, then use the pad. The selection comes back.
- [ ] **Two pads**: the second one also moves in the menu, and does not play while it is open.
- [ ] **Mouse mode** from the menu works for these pads.

### Short button taps no longer stop the main thread — both boxes, pads Android drives

A button let go within 25 ms is kept pressed until 25 ms are over, so that no game misses it. The main
thread slept through that time and everything else waited: sticks, the other pads, the mouse. Now only
that pad's own buttons wait.

- [ ] **Tap A as fast as you can** in a game that counts presses, or on a pad test page on the host. No
      press is lost and none sticks.
- [ ] **Two buttons rolled quickly**, such as A then B: both arrive, in that order.
- [ ] **Move the stick while tapping.** The movement stays smooth.
- [ ] **The TV remote's volume keys** still change the volume at once.

### Leaving while the stream starts really ends the attempt — both boxes

Back during "Establishing connection" closed the screen, but the attempt went on. If it succeeded, nobody
stopped it: the host kept streaming, and the next start waited forever for it to end.

- [ ] **Press Back at once after choosing an app**, then choose it again. The second attempt connects.
      The log says `Stopped while launching` or `Stopped before connecting`, or shows moonlight-core
      giving up.
- [ ] **Press Back a second or two later**, during moonlight-core's own stages. Same, and no error dialog
      appears on the way out.
- [ ] **Press Back just as the picture appears.** The next start works.
- [ ] **With one game running, start another, confirm quitting the first, and press Back at once.** The
      first game is still running on the host, unless the log shows that quitting had begun.
- [ ] **A start that fails**, such as with the host's firewall closed, still ends with the error dialog,
      once.

### Starting again right after a start that failed — both boxes

Sunshine ignores a new launch for 10 s after one that never connected, and the stream then fails. The app
now waits for the rest of that time, with the message "Waiting for the host to be ready…".

- [ ] **Start an app, press Back while it connects, start it again at once.** It says it is waiting,
      then connects within about 10 s. The log has `Waiting N ms for the host to drop the launch`.
- [ ] **Back during that wait** closes the screen at once.
- [ ] **Quit a running stream and start again.** No wait.

### A host that stops answering no longer hangs the app — both boxes

Launch, resume and quit used to wait forever for the host's answer. They now give up after 2 minutes.

- [ ] **A slow launch still works.** In Sunshine, give an app a "do" command that takes 30 s, such as
      `timeout /t 30`. The stream starts after it.
- [ ] **A host that freezes during the launch** (suspend the Sunshine process) ends with an error after
      2 minutes, and the launch is not sent again.

### A host appears online although its local address is dead — both boxes

- [ ] **Add a host by a second address** (a VPN or forwarded one), then make its local address
      unreachable. It shows as online within a second or so, not after several.
- [ ] **At home**, the log's `Parallel poll for … returned address` still names the local address.

### The client keeps its identity — both boxes

- [ ] **Update over an installed version.** Every host is still paired.
- [ ] **A fresh installation** pairs with a host, and is still paired after the app has been stopped and
      started again.

### Back and B close a message — both boxes

- [ ] **Cause an error dialog in a stream**, such as by starting an app on a host that has just been
      switched off. Back on the remote and B on a pad both do what OK does.
- [ ] **The same on the host screen:** open a host's details, and add a host at an address where there is
      none. On the Homatics Back takes another way through Android there than during a stream.
- [ ] **The PIN for pairing** stays on the screen when Back or B is pressed.

### A 4K stream runs at 3840x2160 — both boxes, on a TV that also offers 4096x2160

- [ ] **Start a 4K stream.** The log's `Best display mode` says 3840x2160, not 4096x2160, and the TV's own
      information screen agrees. The picture fills the screen and nothing is cut off at the sides.
      *(Shield, 2027-01-01: the log said 3840x2160. Not checked: the TV's information screen, and
      whether this TV offers 4096x2160 at all.)*

### Sound comes back after the TV or receiver was switched — both boxes

With surround sound over HDMI, everything after such a switch used to be silent.

- [ ] **Stream with 5.1 or 7.1 sound** and switch the TV or receiver to another input and back, or turn
      the receiver off and on. The sound returns within about a second of the picture. The log has
      `Replaced the audio track after its output went away`, and the number of replacements at the end.
- [ ] **The same in stereo.** Android or AAudio does it alone there, usually without that line.

---

## 46. The rest of the September latency audit

The commits of `perf/audit-batch-3` that section 44 left out, adapted to the code they met. They build
and the unit tests pass; **nothing in this section has been checked on a device**.

### Vendor low-latency keys on the first attempt — both boxes

A decoder that advertises `FEATURE_LowLatency` used to get `KEY_LOW_LATENCY` and nothing else. The first
attempt now adds the vendor's key and `KEY_PRIORITY`; the second is what the first used to be. The
Shield's decoders advertise it too, so there the change adds `KEY_PRIORITY`.

- [ ] **Which attempt succeeds.** `Decoder configuration try: 0` in logcat with no `try: 1` after it. A
      `try: 1` means that the box refused the new keys and is back where it was; record which box.
- [ ] **Section 28's percentiles**, before and after, on the Homatics with H.264 first: its vendor key is
      the one credited with lowering latency there.
- [ ] `Input dequeues over 20 ms` in the end-of-stream summary is no higher than before. The Shield had
      four of 20 to 151 ms at the start of a stream on 2027-01-01, before this change.

### Decoder asked for the stream's operating rate — both boxes

An experiment, in a commit of its own. Nobody knows yet whether either decoder acts on it; remove it if
neither does.

- [ ] `Decoder configuration try: 0` still succeeds. On the Shield, note whether logcat has ACodec's
      `failed to set operating rate`, which is harmless.
- [ ] **Section 28's percentiles over the first ten seconds of a stream**, with and without this commit.
      The point is that the decoder picks its clock at the start instead of working up to it.

### Native stream threads at `THREAD_PRIORITY_DISPLAY` — both boxes, the Homatics first

- [ ] **They moved.** `adb shell ps -T -l -p $(adb shell pidof com.limelight.unofficial)` during a stream:
      `VideoRecv`, `AudioRecv`, `AudioDec`, `ControlRecv` and `InputSend` show `NI` -4, the renderer -8.
- [ ] **The slowest frames got faster:** section 28's p99 and maximum, before and after.
- [ ] **The decoder did not lose out.** The receive thread also decrypts and repairs, and competes with
      the codec's own threads. If section 28's time to the decoder rises, go back to 0.

### Address probe alongside the server info request — both boxes

- [ ] **The packet size is unchanged:** 1392 on the LAN, 1024 over a VPN. It comes from the probe.
- [ ] **A launch is no slower**, from the tap to the first `Decoder configuration try`.

### Unchanged USB reports are not sent — a Pro Controller on a cable

- [ ] **Everything still arrives:** every button, stick and trigger, and nothing sticks after twenty fast
      presses. At rest, the packet rate to the host's control port falls from about 120 a second to almost
      nothing.
- [ ] **Mouse mode with a stick held.** Hold a stick, switch to mouse mode (Start held) and back. The
      character stops in mouse mode, and moves again after it without the stick having been let go.
- [ ] **A pad connected before the stream starts** is there and works from the first press.
- [ ] **Section 12's two-pad check:** an idle USB pad does not hide or undo the other pad's input.

### Pad sensors off the main thread — a pad with a gyro that Android handles

- [ ] Motion reaches a game that uses it, as before, and stops when the pad is unplugged.

### Decoder probe remembered — the Homatics

- [ ] `supports known low latency option` is logged once per decoder after the app starts, and not again
      for the second stream.

### Wireless frames: destination address compared in place — an Xbox Wireless Adapter

- [ ] Pairing, connecting, disconnecting and input work with a pad on the adapter.

### Dead code for phones, tablets and emulators — both boxes

- [ ] **H.264, HEVC and AV1** each still choose the decoder they did before, and a stream recovers after
      packet loss.
- [ ] **Start+LB and Start+RB** still act as Select and Guide on a pad without those buttons, and a mouse
      still clicks.

### Not carried over

- **One TLS context for all requests to a host.** It makes the client resume TLS sessions. Sunshine
  asks for a client certificate but sets no session ID context, and OpenSSL then fails the second
  handshake, so the launch would fail after the server info request. Reproduced on a PC with OpenSSL
  4.0.4 and a server set up like Sunshine's, not with Sunshine itself.
- **Keeping the HTTP connection open for three seconds.** Each poll makes its own `NvHTTP` with its own
  pool, so polls would not share it, and OkHttp can repeat a request that fails on a reused connection:
  a launch might be sent twice.
- **Caching the codec list.** `MediaCodecList` already does that.

---

## 47. Controller information in the game menu

Game menu, Controllers, Controller information: a row for each pad that our own Xbox driver runs, with its
firmware and hardware version and USB ID. An Elite Series 2 (`0b00`) also has a line for each profile: a
full dot if it is the selected one, then the rumble strength of the left and right grip and trigger motors,
0 to 100. Nothing is written to the pad.

      Controller 1: FW 5.23.6.0 · HW 5.6 · 045e:0b00
      ● 1 · Rumble L 0 · R 0 · LT 0 · RT 0
      ○ 2 · Rumble L 100 · R 100 · LT 100 · RT 100

Reading a profile is not in MS-GIPUSB. Others worked it out from USB captures of other firmware.

*First try, Shield, 2027-01-01, Elite Series 2 on the adapter, firmware 5.23.6.0:* the pad answers, in the
documented form. Asked for three profiles at once it answered only the last, and it sent that answer four
times, 250 ms apart. They are now asked for one at a time, and the receipt we send back no longer calls the
answer a system message.

*Second try, same day and pad:* all three answered, once each, within 50 ms. Profile 1 was the selected one
with all four strengths at 0, which is why the pad did not rumble (section 6). Profiles 2 and 3 were at 100.
The pad then reported 1, 2 and 3 as selected, one after the other. No reading without a profile yet.

- [x] **The pad answers.** Open Controllers in the game menu: logcat has `Profile 1`, `Profile 2` and
      `Profile 3`, once each, with a status and four strengths. The same line four times means that the
      pad still does not accept our receipt.
- [ ] **Other messages are still accepted.** The receipt changed for every message a pad wants one for. The
      guide button works, and a headset in the pad's jack is still found. What a guide press does is up to
      the host (Steam, Game Bar), so check it on a gamepad test page there, where it is B16.
      *Guide button, same day and pad:* twelve presses and releases, once each although the pad asks for a
      receipt for them, and a gamepad test page on the host showed them (B16). Steam's Big Picture did
      nothing with them, which is between Steam and the host.
- [x] **The selected profile is followed.** With one, two and three lights on, the full dot is at 1, 2 and 3.
      After pressing the profile button, go back to Controllers and in again.
- [ ] **No light means no full dot.**
- [ ] **The text fits** on both boxes: no line is cut off or wrapped.
- [ ] **The strengths are right.** Compare them with Xbox Accessories on a PC, with a different value for
      each motor.
- [ ] **The pad is otherwise unaffected:** input, rumble and the guide button while the menu is opened ten
      times in a row, and its profiles in Xbox Accessories afterwards.
- [ ] **Any other Xbox pad** shows one line, without profiles.

---

## Hardware still needed

| Needed for | Hardware |
|---|---|
| §2 in full | Nintendo Switch Pro Controller + USB cable |
| ~~§3 latency claim~~ | ~~A device with the AudioTrack fast-path bug~~ — met: the Homatics is one, measured at 169.6 ms vs 22.6 ms |
| §3 surround | 5.1 or 7.1 output on the host |
| §4 pads | Xbox Series S/X pad, 8BitDo pad, PowerA Pro |
| §4 decoder | Amlogic-based Android TV device |
| §1 Win+Shift+Left | Dual-display host |
| §6 rumble | Wired Xbox pad **and** a wireless pad + Xbox Wireless Adapter, to compare the two |
| §6 duplicate pads | Xbox Wireless Adapter, ideally with four pads |
| §6 refresh rate | Display running a fractional mode (59.94/29.97/23.976 Hz) |
| §7 battery, extended status | Xbox Series X\|S pad, plus a play-and-charge kit or USB cable |
| §7 JNI input path | Four pads on one adapter, for a sustained session |
| §8 metadata | Any adapter pad; ideally several generations, since what they report is the point |
| §9 v2 security | An Xbox Elite Series 2 — it asks for v2, and the exchange is verified against it |
| §9 multi-pad | Four pads on one adapter, to confirm per-pad sequence pools |
| §10 pad audio | Two adapter pads with integrated 3.5 mm jacks, and wired headphones for each |
| §11 Steam type | A Valve Steam Controller, and a HORIPAD for Steam for the negative case |
| §12 both items | A USB-driven pad *and* an Android-enumerated pad, connected together |
| §13 motion | A pad with a gyro (Switch Pro, DualSense, DualShock 4) + a host game that requests it |
| §16 intra refresh | Sunshine host on an NVIDIA GPU |
| §17 refresh rate | A display or output mode that reports a fractional rate (59.94, 29.97, 23.976) |
| §17.1 sub-50 fractional | A 23.976 or 29.97 Hz output mode specifically — 59.94 takes the other branch and cannot settle it |
| §18.2 two-client check | A second Moonlight client against the same host |
| §30 debug boxes | Shield: a debug build in min-latency for the presented counter, then cap-FPS for the gating check. Homatics: any build in min-latency. The mechanism itself is verified on the Shield's release build |
| §31 ladder | A rechargeable adapter pad run down to critical, a play-and-charge cable for the charge-only case, and a cabled pad with its battery pack removed for the type-0 case |
| §41 label | Two pads in different battery states, one of them a GIP pad, plus the battery-less cabled pad from §31 for the "wired" case |
| §19 | Both target devices; the survey differs per SoC |
| §26 badge centring | Either box, on a television at normal viewing distance |
| §20 | The Homatics specifically — the Shield cannot verify a change scoped to `armeabi-v7a` |
| §22 LED presets | Any adapter pad; a second pad to check one connecting mid-stream, and a cabled pad for the wired path |
| §23 back navigation | Both target devices — the API 30/34 split is the point of the check |
| §23 Controllers screen | A device with no USB host support, or a build run with the feature absent, for the dependency-crash path |
| §25 | The Homatics on a 1080p60 display, streaming H.264 — the Shield keeps RFI and never runs the patch |
| §28 batches | Both batches re-run back to back, to separate HDR from a display renegotiation |
| §33 | Either box with two or more paired hosts; the TV channel prompt needs a freshly paired host |
| §44 | Both boxes for audio, the Homatics for ADPF, and a cabled Xbox One and Xbox 360 pad for the report buffer |
| §45 input | The Shield, with a pad and a mouse that Android handles itself, not one on the USB driver |
| §46 | Both boxes, a Pro Controller on a cable, an Xbox Wireless Adapter with a pad, and a pad with a gyro that Android handles |
| §47 | An Elite Series 2 with known profiles, a PC with Xbox Accessories to compare, and any other Xbox pad |
| §36 dongle | An Xbox Wireless Adapter and a pad, on either box |
| §38 Wi-Fi locks | The Shield streaming over Wi-Fi, for the high-perf lock A/B |
| §38 HDR | An HDR10 display on the Homatics, to compare the per-display and per-mode HDR types |
| §39 wake-up | A host that sleeps, and a way to wake it (Wake-on-LAN from the box, or by hand) |
