# Prompt for Gemini in Android Studio: the Road Nav app (stage 6)

**For you, before pasting:**
1. Android Studio → New Project → **Empty Activity** (Compose). Name `Road Nav`, package
   `dev.roadmonitor.nav`, save location `…/nRF/road_monitor/android`, language Kotlin,
   minimum SDK **API 31**. Let it sync.
2. Phone: Settings → About phone → Software information → tap Build number 7 times;
   Developer options → USB debugging on; plug it in and allow the PC.
3. Open Gemini (agent mode), paste everything below the line, and let it do
   **Milestone 1 only**. Paste "Now do Milestone 2" only after the capture checks out.

The protocol below must match `SPEC.md` section 10 ("Protocol v1"). Change both or neither.

---

You are building **Road Nav**, a small Android app in this project (Kotlin, Jetpack Compose,
package `dev.roadmonitor.nav`, minSdk 31, compile/target SDK as the template set them). It
reads Google Maps' turn-by-turn navigation notification and forwards the next instruction
over Bluetooth LE to a bike display: a Seeed XIAO nRF52840 board with a 240×240 round
screen. That firmware already exists. The app's job is only to pull the instruction out of Maps
and send it in the exact byte format below. The phone is a Samsung Galaxy S24, probably on
Android 16 (One UI 8). The app is for personal use and is sideloaded, never published.

Work in two milestones. **Do Milestone 1, then stop**, build, run the unit tests, and tell me
how to test it on the phone. Don't start Milestone 2 until I ask.

## Ground rules

- Kotlin + Compose from the template. **No third-party libraries**: only the AndroidX/Compose
  libraries the template already has (add `androidx.lifecycle` service/compose pieces only if
  you need them). No Hilt, Room, Retrofit, or BLE libraries.
- Keep it small and readable: one responsibility per file, no speculative features, no
  analytics, no INTERNET or location permission.
- Pure logic (parser, image conversion, protocol encoding) uses no Android types, so it is
  unit-tested on the JVM (`src/test`). Android-specific code stays thin around it.
- Log with `android.util.Log`, tag `RoadNav`.
- Don't invent Google Maps notification fields. The capture tool in Milestone 1 exists to
  discover them. Use the initial mapping below and keep it in one function that's easy to
  change.
- Privacy: captures contain street names. They stay in the app's own storage until I
  export them.

## Milestone 1: capture and parse Maps (no Bluetooth)

**Files:** `MainActivity.kt`, `MapsListenerService.kt`, `NavRepository.kt`,
`NavParser.kt` (pure), `Images.kt` (pure), `TextRender.kt`, `CaptureStore.kt`.

1. **`MapsListenerService`** extends `NotificationListenerService`, declared in the
   manifest with `android.permission.BIND_NOTIFICATION_LISTENER_SERVICE` and the
   `android.service.notification.NotificationListenerService` intent filter. It handles only
   package `com.google.android.apps.maps`:
   - `onListenerConnected`: process the Maps notifications already in
     `activeNotifications`.
   - `onNotificationPosted`: capture it (if recording) and parse it.
   - `onNotificationRemoved`: capture a "removed" event. If it was the navigation
     notification, set the state to "navigation ended".

2. **`NavRepository`**: an app-wide singleton holding a `StateFlow` of the current
   `NavInstruction?` (null = not navigating), plus the latest raw snapshot for the UI.

3. **`NavParser` (pure).**
   - Input: `NavSnapshot(title, text, subText, bigText, category, isOngoing, flags,
     largeIcon: ArgbImage?)`.
   - Output: `NavInstruction(distance, instruction, eta, arrow: ArgbImage?)`, or null when the
     snapshot isn't the navigation notification.
   - **Initial mapping, to be confirmed by captures:**
     - It's the navigation notification if `category == "navigation"` or `isOngoing`.
     - distance = title; instruction = text, else bigText; eta = subText; arrow = largeIcon.
   - Read the large icon from `notification.getLargeIcon()`, or from extras
     `android.largeIcon`, which may hold an `Icon` or a `Bitmap`. Draw it into an ARGB_8888
     bitmap and copy its pixels into `ArgbImage(width, height, IntArray)`.

4. **`Images.kt` (pure).**
   - Types:
     - `ArgbImage(w, h, pixels: IntArray)`.
     - `AlphaImage(w, h, alpha: ByteArray)`: one byte per pixel, 0 = background,
       255 = full colour, row by row.
   - `toAlphaMask(src, outW = 80, outH = 80)`:
     - Icon on a transparent background (≥ 5 % of pixels with alpha < 250) → mask =
       alpha × L / 255. L = luminance (0.299R + 0.587G + 0.114B) for a light icon (the
       opaque pixels' mean luminance ≥ 128), else 255 − luminance. White stays bright and
       grey parts stay dimmer.
     - Opaque image → mask = luminance, inverted if the mean luminance is > 128 (dark
       arrow on a light background).
     - Crop to the bounding box of mask > 16.
     - Scale to fit outW×outH keeping the aspect ratio (area-average when shrinking,
       bilinear when enlarging).
     - Centre the result in an outW×outH image padded with 0.
     - An empty mask gives all zeros.

5. **`TextRender.kt` (Android).** `renderText(text, w = 144, h = 32): AlphaImage`.
   - White, anti-aliased, medium-weight sans-serif, centred, on a transparent ARGB bitmap,
     using `StaticLayout`.
   - Pick the largest size from 24 px down to 12 px at which the text fits in at most
     2 lines within w×h.
   - At 12 px, ellipsize the end of line 2.
   - Return the bitmap's alpha channel.
   - Any language works; Turkish letters must render.

6. **`CaptureStore`.** While the "Record captures" switch is on:
   - Write a session folder `filesDir/captures/<yyyyMMdd-HHmmss>/` containing
     `events.jsonl`.
   - Write one JSON line per posted or removed Maps notification, with these fields:
     - `t` (epoch ms), `event`, `key`, `id`, `tag`, `channelId`, `category`
     - `flags`: the raw int, plus the names of the flags you know, including
       `FLAG_PROMOTED_ONGOING` when the SDK has it
     - `isOngoing`, `when`, `template` (extras `android.template`)
     - `actions`: the action titles
     - `extras`: **every** key, mapped to `{type, value}`. Values are cut to 500 chars;
       nested Bundles go one level deep.
   - Save images as PNG named `img_<first 8 hex of SHA-1 of the pixels>.png`, saving each
     image only once, and reference them by file name:
     - the large icon and small icon
     - any Bitmap or Icon found in extras
     - best effort: `contentView` and `bigContentView` rendered with
       `RemoteViews.apply(...)` into a 400 dp wide bitmap. Catch any Throwable.
   - Skip a post identical to the previous one (same extras text and image hashes) and
     count the skipped ones.
   - Buttons: **Export** (zip the captures, then share them via `FileProvider` and
     `ACTION_SEND`) and **Delete captures**.

7. **UI (`MainActivity`, Compose, one screen).**
   - Notification access status and a "Grant notification access" button:
     - Open `ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS` for this component; fall back
       to `ACTION_NOTIFICATION_LISTENER_SETTINGS`.
     - Show this hint: "If the switch is greyed out: App info → ⋮ → Allow restricted
       settings."
   - The record switch, the capture count and the skipped count.
   - The last snapshot's raw title, text, subText, category, flags and template, plus the
     parsed fields.
   - **Board preview:** a black 240×240 circle scaled 2× with nearest-neighbour, so the
     pixels show. Inside it:
     - the arrow mask in white (80×80) near the top
     - the distance in a large font
     - the text mask in white (144×32) below
   - The preview must use exactly the bytes that will be sent.

8. **Unit tests.**
   - `NavParserTest`: mapping, a non-navigation notification, and a missing large icon.
   - `ImagesTest`: a transparent-background arrow uses alpha; an opaque light background
     inverts luminance; aspect ratio and centring; an empty input gives zeros; output is
     always 80×80.

**Done when:** the project builds, `./gradlew test` passes, and you give me the steps to
install, grant access and run a capture.

## Milestone 2: forward to the board over BLE

**New files:** `NavProtocol.kt` (pure), `BleLink.kt`, `ForwardService.kt`; tests
`NavProtocolTest`, `BoardAssemblerTest`.

### Protocol v1 (app → board); don't change it

- **Service** `96380001-d9a3-4efa-ab9b-09316d025c94`.
- **Characteristic** `96380002-d9a3-4efa-ab9b-09316d025c94` (write, write without
  response).
- One write is one message of at most (ATT MTU − 3) bytes. Numbers are little-endian.

| Type | Bytes | Meaning |
|---|---|---|
| `0x01` distance | `01`, then 1–16 bytes of ASCII | distance to the next turn, shown as sent (`"120 m"`); replace any char outside 0x20–0x7E with `?`; truncate to 16 bytes |
| `0x02` image chunk | `02`, slot, id, w, h, offset (u16), then pixels | slot 0 = arrow, always 80×80; slot 1 = text, always 144×32; pixels are the `AlphaImage` bytes; a chunk carries `[offset, offset + n)` of them, n ≤ MTU − 3 − 7 |
| `0x03` end | `03` | navigation ended |

**Image rules:**
- Send each image's chunks in order, starting at offset 0, each continuing exactly where the
  previous one ended. The board drops an image whose chunks don't line up and waits for the
  next offset 0.
- Each new picture in a slot gets the next id, mod 256. Re-sending with the same id costs
  the board nothing.

**Timing:**
- On every parsed Maps update, send the images whose content changed (compare the mask
  bytes) with a new id, then send `0x01`.
- While navigating, also send `0x01` at least every 5 s, and re-send both images with
  their current ids every 30 s.
- When navigation ends, send `0x03` once.
- The board falls back to its own screen after 15 s without a message.

### BleLink

1. **First connection.**
   - Scan for up to 10 s with a `ScanFilter` on device name `road_monitor` (filter by name:
     the board may not advertise this service's UUID).
   - Save the address in SharedPreferences.
   - Connect with `connectGatt(context, false, callback, TRANSPORT_LE)`.
2. **Later connections.**
   - Use `connectGatt(context, true, …)` on the saved address, so Android reconnects
     whenever the board is in range.
   - A "Forget board" button clears the saved address.
3. **On connect.**
   - Call `requestMtu(247)`, then `discoverServices()`.
   - Find the characteristic. If it's missing, show "board firmware has no nav service" and
     stay connected.
   - Use payload = MTU − 3.
4. **Writes.**
   - One queue, one operation in flight. Wait for `onCharacteristicWrite` before sending
     the next.
   - On API 33+, use `writeCharacteristic(ch, bytes, WRITE_TYPE_NO_RESPONSE)` and check
     the returned status code; on busy, retry after 20 ms. On API 31–32, use the old
     setValue path.
5. **After a disconnect**, drop queued messages. On reconnect, send the full current state:
   both images, then the distance.
6. **Don't touch other services or connection settings.**
   - The board also serves the Nordic UART Service, which another app may be using on
     the same link.
   - No bonding.
   - Don't call `requestConnectionPriority(HIGH)`.

### ForwardService

- A foreground service with `foregroundServiceType="connectedDevice"`, and a persistent
  notification "Road Nav: searching / connected / forwarding".
- It owns `BleLink`, collects `NavRepository`, applies the timing rules above, and returns
  `START_STICKY`. It's started and stopped from the UI.
- Permissions:
  - Request at runtime before starting: `BLUETOOTH_SCAN` (with
    `usesPermissionFlags="neverForLocation"`), `BLUETOOTH_CONNECT`, and
    `POST_NOTIFICATIONS`.
  - Also declare `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_CONNECTED_DEVICE` in the
    manifest.

### UI additions

- Start/stop forwarding.
- Connection state, MTU, last message sent and when, bytes sent, failed writes.
- **Send test pattern:** a left-turn arrow drawn in code as an 80×80 mask, the text "Test:
  turn left onto Test Road", and distance "123 m". This checks the board without Maps.
- A "Battery: set Unrestricted" button that opens this app's App info page
  (`ACTION_APPLICATION_DETAILS_SETTINGS`), with the hint "Battery → Unrestricted". Samsung
  stops background apps otherwise.

### Tests

- `NavProtocolTest`:
  - ASCII replacement and truncation.
  - Chunking at MTU 23, 185 and 247: header fields, contiguous offsets, total = w·h,
    and no chunk over MTU − 3.
  - Id wraps from 255 to 0.
- `BoardAssemblerTest`: a small Kotlin model of the board's rules (offset 0 starts an image;
  a chunk must continue at the expected offset with the same slot/id/w/h; complete at w·h
  bytes).
  - Encoded chunks reassemble byte for byte.
  - Dropping one chunk leaves the image incomplete.
  - A re-send with the same id after completion changes nothing.

**Done when:** `./gradlew test` passes and the app builds. On the board with the stage 6
firmware:
- The test pattern appears within 1 s.
- A real Google Maps cycling navigation with the phone screen off for 10 minutes keeps the
  board in step.
- Resetting the board mid-route gets the current instruction back within a few seconds.
