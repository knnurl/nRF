# Prompt for Gemini in Android Studio: Road Nav fixes (after the first review)

**For you, before pasting:**
1. Android Studio → File → Open → `…/nRF/road_monitor/android`, and let it sync.
2. The project has no Gradle wrapper yet (`gradlew`, `gradlew.bat`,
   `gradle/wrapper/gradle-wrapper.jar`; Gemini can't write the .jar). Generate it from the
   Gradle tool window (Tasks → build setup → **wrapper**), or copy those three files
   from any new Android Studio project.
3. Open Gemini (agent mode) and paste everything below the line.

Nothing here changes protocol v1 (`SPEC.md` section 10).

---

You wrote **Road Nav** in this project (milestones 1 and 2 of the earlier prompt): it reads
Google Maps' navigation notification and writes protocol v1 to the bike board over BLE. The
board's firmware with the nav service is now flashed. A code review found the problems
below. **Fix exactly these**, keep the protocol and the file layout, and change nothing
else.

## Ground rules (unchanged)

- Kotlin + Compose. No new libraries.
- Pure logic has no Android types and is unit-tested on the JVM.
- Log tag `RoadNav`. No INTERNET or location permission.
- Small, readable changes; no speculative features.

## What the board does (its receiver is fixed; the app must fit it)

- `0x03`, or **15 s without any message**, ends navigation on the board. It then forgets
  the distance, both images and the ids it was showing.
- A complete image whose id equals the one the board is showing is ignored.
- A chunk that doesn't continue the current image exactly (same slot, id, w, h;
  offset = bytes so far) drops that image until the next offset-0 chunk.

## A. Bugs to fix

1. **Test pattern doesn't start forwarding** (`ForwardService.onStartCommand`,
   `ACTION_SEND_TEST`). It calls `bleLink.start()` but never starts the collector or
   ticker, while the UI already shows "Stop forwarding". Call `startForwarding()` there.
2. **Stop leaves an ongoing "Road Nav: Idle" notification.** `BleLink.stop()` posts
   `updateState("Idle")` while `forwarding` is still true, after `stopForeground` has
   already run. Set `forwarding = false` first, and cancel `NOTIFICATION_ID` in
   `onDestroy`.
3. **Arrow conversion can erase a white arrow** (`Images.toAlphaMask`). On a transparent
   background, if the opaque pixels vary in tone (a grey roundabout exit, a dark outline),
   `usePureAlpha` is false. The mean luminance is then > 128, so the white body is
   inverted to 0. Replace the rule with:
   - If at least 5 % of the pixels have alpha < 250 (an icon on a transparent
     background): `mask = alpha × L / 255`.
     - `L` = luminance when the opaque pixels' mean luminance is ≥ 128 (light icon).
     - `L` = 255 − luminance when it is < 128 (dark icon).
     - This keeps white parts bright and grey parts (other roundabout exits) dimmer.
   - Otherwise (an opaque image): luminance, inverted when the mean luminance is > 128.
   - Cropping, scaling and centring stay as they are.
4. **A failed scan never retries** (`BleLink` `onScanFailed`). Post `connectOrScan()`
   after `RESCAN_DELAY_MS`, as the scan timeout does.
5. **A failed service discovery leaves a dead link.** In `onServicesDiscovered` with a
   non-success status, and wherever `discoverServices()` returns false (the MTU
   callback, the MTU fallback):
   - Close the gatt and reconnect after ~1 s (the B5 path). Don't call
     `disconnect()`: it also cancels autoConnect, so the link never comes back
     (corrected in round 2 below).
   - Add a 10 s discovery timeout that does the same.
6. **The write queue can stall forever.** If one `onCharacteristicWrite` never comes,
   `inFlight` stays set. Add a 1 s watchdog per write that closes the gatt and
   reconnects. Android keeps the gatt "busy" until that callback arrives, so clearing
   `inFlight` alone doesn't help (corrected in round 2 below).
7. **A new route can start without images.** When navigation ends, `ForwardService` sends
   `0x03` (the board forgets its images) but keeps `lastArrowMask` and `lastTextMask`. A
   next route whose first arrow matches isn't sent for up to 30 s. On end:
   - Set both masks to null and reset the image timer.
   - Also clear the masks and pending state when the test pattern is superseded.
8. **Any ongoing Maps notification ending ends navigation**
   (`MapsListenerService.onNotificationRemoved`). End navigation only when
   `sbn.key == activeNavKey`. Leave `NavParser`'s "is navigation" rule as it is for now:
   the capture will decide it.
9. **A stale instruction survives a listener restart** (`onListenerConnected`). If no
   active Maps notification parses as navigation, call `NavRepository.clearNavigation()`.

## B. Real-device robustness (Samsung S24, Android 14–16)

1. **Ids:** start `arrowId` and `textId` at a random value 0–255. If they start at 1 after
   every app restart, the board can ignore a new arrow that reuses the id it is still
   showing.
2. **Re-send images after a silence:**
   - Before sending anything, if more than 12 s have passed since the last message
     actually written, re-send both current images first. The board forgets them after
     15 s of silence.
   - While navigating, hold a `PARTIAL_WAKE_LOCK` (declare `WAKE_LOCK`; give it a timeout,
     renewed by the ticker),
     so the 5 s ticker keeps running with the screen off. Release it on end and on stop.
3. **`startForeground` can throw.** Check BLUETOOTH_CONNECT first, wrap the call, and on
   `SecurityException` or `ForegroundServiceStartNotAllowedException` log it, update the
   UI state and `stopSelf()`. No crash loop on a START_STICKY restart.
4. **Bluetooth toggled during a ride:** register for
   `BluetoothAdapter.ACTION_STATE_CHANGED`.
   - On OFF: close the gatt and clear the queue.
   - On ON: `connectOrScan()`.
   - Also retry when "Bluetooth off" was seen at start.
5. **Error disconnects:** for a disconnect status other than 0 (success), 8 (supervision
   timeout), 19 (remote terminated) or 22 (local host terminated), autoConnect may never
   recover (status 133 and 257 are common). `close()` the gatt and reconnect to the saved
   address after ~1 s.
6. **Board already connected to another app:** the board allows 1 connection and stops
   advertising while the serial logger app holds the link, so a first-time scan finds
   nothing. Before scanning:
   - Look in `BluetoothManager.getConnectedDevices(BluetoothProfile.GATT)` for a device
     named `road_monitor`.
   - If you find it, connect to it directly (Android shares the link) and save its
     address.
7. **Distance text:** before the ASCII check in `NavProtocol.encodeDistance`, map Unicode
   spaces (U+00A0, U+2007, U+202F, and other `Character.isSpaceChar`) to `' '`.
   Otherwise "120 m" can arrive as "120?m".
8. **Listener rebind:** in `onListenerDisconnected`, call
   `requestRebind(ComponentName(this, MapsListenerService::class.java))`.
9. **Capture work off the main thread:** run `CaptureStore` recording and export on one
   single-thread executor; BLE writes and parsing must never wait for PNG encoding or
   SHA-1.
   - Cap a session at 2000 events or 50 MB, then stop recording and show it in the UI.
   - Delete old export zips before making a new one.
10. **Queue hygiene:**
    - If a chunk of an image fails (retries exhausted), drop that image's remaining
      queued chunks. The board would reject them anyway.
    - When a newer image for a slot is queued, drop the older image's chunks that haven't
      been written yet.
    - Never drop distance or end messages.
11. **Permissions:** only the Bluetooth permissions are required to start forwarding. If
    POST_NOTIFICATIONS is denied, forward anyway (the foreground notification may not
    show).
12. **Privacy:**
    - Add `dataExtractionRules` (Android 12+) that exclude the captures from cloud backup
      and device transfer.
    - Don't put the instruction text in log lines; distance and ids are fine.

## C. Make the timing rules testable

Move the "what to send when" decisions out of `ForwardService` into a pure class
`NavScheduler` (no Android types):
- Its inputs: an instruction update (arrow mask, text mask, distance), a tick at time t,
  navigation ended, link ready (reconnect), a message actually written at time t, and the
  test pattern.
- It returns the list of protocol messages to enqueue.
- Its ids start from an injectable `Random`.
- `ForwardService` only feeds it events and enqueues what it returns.

## D. Tests (JVM)

- **`ImagesTest`:**
  - A white + grey shape on transparent: the white part is ≈ 255 and the grey part
    roughly mid-range.
  - A black arrow on transparent → ≈ 255.
  - An opaque light background still inverts.
- **`NavSchedulerTest`:**
  - The first update sends both images, then the distance.
  - An unchanged update sends only the distance.
  - A distance at least every 5 s; both images every 30 s with the same ids.
  - End sends `0x03` and clears the images, so the next route's identical arrow is sent
    again with a new id.
  - More than 12 s since the last write → images before the distance.
  - Link ready → full state.
  - The test pattern followed by a route.
  - Random starting ids wrap 255 → 0.
- **`NavProtocolTest`:** NBSP and narrow NBSP become spaces.
- The existing `BoardAssemblerTest` still passes. Add one case where
  `NavScheduler`'s output, fed through it, ends with both images complete after a
  simulated 13 s gap.

## E. Also

Add `android/.gitignore`:
- `.gradle/`, `local.properties`, `.idea/`, `*.iml`, `.kotlin/`, `captures/`, and
  `build/` in every module.
- Keep the wrapper files tracked.

**Done when:**
- The project syncs and builds, and `./gradlew test` passes.
- You list what changed per item (A1–E).
- You list anything you couldn't do and why.

---

# Round 2 (paste separately, after round 1)

A read-through of your round-1 changes found that two of my instructions were wrong about
Android's GATT stack, plus three smaller issues. Fix exactly these; nothing else changes.

1. **`BluetoothGatt.disconnect()` also cancels the autoConnect background connection**,
   so after it the link never comes back. Add one helper in `BleLink`,
   `resetLink(reason: String)`, which:
   - logs the reason and calls `closeGattInternal()`;
   - clears the queue and `inFlight`;
   - removes the watchdog, busy-retry, discovery-timeout and MTU-fallback callbacks;
   - posts `errorReconnectRunnable` after `ERROR_RECONNECT_DELAY_MS`.

   Use it instead of `g.disconnect()` in `discoveryTimeoutRunnable`, in
   `startServiceDiscovery` (`discoverServices()` returned false) and in
   `onServicesDiscovered` (failure status).
2. **The write watchdog can't recover a lost callback.** `BluetoothGatt` stays busy until
   `onCharacteristicWrite` arrives, so every later write returns BUSY. In
   `writeWatchdogRunnable`, count one failed write and call `resetLink("write timed out")`.
   The reconnect's `onReady` resends the full state.
3. **Late callbacks.** In `onCharacteristicWrite`:
   - also `handler.removeCallbacks(busyRetryRunnable)`;
   - do nothing (don't count it, don't call `onMessageWritten`) when `inFlight` is null.
4. **`onWriteFailed` drops too much.** It removes every queued chunk with the failed
   image's (slot, id), including a later full resend of that image, whose offset-0 chunk
   would have repaired the board.
   - Stop at the first queued chunk of that image with offset 0 (`bytes[5] == 0 &&
     bytes[6] == 0`).
   - Make this rule a pure function, and add a JVM test: chunks of the failed image are
     removed up to the next offset-0 chunk of the same image; distance and end messages
     and other images are never removed.
5. **`CaptureStore` renders `RemoteViews` off the main thread**, which Android doesn't
   support (views can need a Looper). Run `RemoteViews.apply`, measure and draw for
   `contentView` and `bigContentView` on the main thread. Hand the resulting `Bitmap` to
   the executor for hashing and PNG writing.

**Done when:** it builds, `./gradlew test` passes, and you list what changed per item.
