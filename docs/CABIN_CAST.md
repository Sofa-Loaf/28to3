# Cabin Cast

Cabin Cast puts an Android phone screen and sound on a Tesla (or other car) browser. The phone and car share the phone hotspot. There is no account and no cable.

This is an original 28to3.me implementation. It is not affiliated with other Tesla mirroring products.

## User flow

1. Turn on the Android phone hotspot.
2. Connect the car to that hotspot.
3. In the car browser, open `https://28to3.me/cast/` (or `/cast/` on this Pages site).
4. In the Cabin Cast app, tap **Start Casting** and allow the Android screen-capture prompt.

Stay parked while setting this up and while using the car screen.

## How pairing and streaming work

Picture and sound stay on the hotspot. A small signaling process only exchanges session messages.

1. The app captures the screen with `MediaProjection` and, where the OS allows, device audio with `AudioPlaybackCapture`.
2. Video is encoded as H.264. Audio is encoded as AAC.
3. The phone always serves a local viewer at `http://<hotspot-ip>:8787` and a WebSocket stream at `/stream`. That path needs no signaling server.
4. For the public `https://28to3.me/cast/` page, the phone and car both connect to the signaling server over WSS. Signaling relays SDP and ICE only. The encoded frames then move over a WebRTC data channel directly between phone and car.
5. Auto-find: if one casting phone and the car viewer share a public IP, signaling pairs them. A phone hotspot usually NATs the car through the phone, so both show the same public address.
6. Fallback: the app shows a 4-character code and the phone’s local address. The viewer can join with the code. Opening the local address loads the viewer from the phone, which avoids mixed-content blocks on the HTTPS site.

STUN may be used so each side can learn addresses. No TURN relay is configured, so media is not forwarded through a relay.

## Why this split

An HTTPS page cannot open `ws://192.168.x.x` (mixed content). Serving the car page from the public site still lets the stream stay local if WebRTC can connect on the hotspot. If the car browser cannot do that, the local HTTP viewer is the reliable fallback.

GitHub Pages cannot host the WebSocket signaling process. Deploy `signal/` on a host that supports WSS, then set `signalUrl` in `cast/config.js` and `SIGNAL_URL` in the Android build (`-PcabinCastSignalUrl=wss://…`).

## Honest limits

- Netflix and other DRM apps usually capture as a black picture.
- Android always shows a consent prompt before screen capture.
- Some apps opt out of playback capture, so those apps can be silent on the car.
- Tesla browser support varies by model and software version. MCU2/MCU3 cars with a current browser are the realistic target. Older browsers may need the local address.
- Use while parked.

## Build the Android app

Needs JDK 17+ and Android SDK 36.

```bash
cd android/cabin-cast
./gradlew assembleRelease bundleRelease
```

Outputs:

- `app/build/outputs/apk/release/app-release.apk`
- `app/build/outputs/bundle/release/app-release.aab`

Without `keystore.properties`, the release build is signed with the debug key so it can be installed for testing. Play needs an upload key:

```
storeFile=/absolute/path/upload.jks
storePassword=…
keyAlias=…
keyPassword=…
```

Install a test APK:

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
```

## Play publishing (not done here)

- Create the Play listing, screenshots, and content rating.
- Host a privacy policy URL. The site policy is `https://28to3.me/privacy.html`.
- Turn on Play App Signing and upload the AAB signed with the upload key.
- Declare the media projection foreground service and the screen-capture / microphone permissions in the Play Console forms.
- Target API 36 is already set for current Play requirements.
- Do not publish until signaling is hosted if the public `/cast` page should auto-find the phone.

## Local test without a phone

```bash
cd signal && npm install && npm start
python3 -m http.server 8080
```

Open `http://127.0.0.1:8080/cast/lab.html`, tap **Start simulated cast**, then open `http://127.0.0.1:8080/cast/`. The lab sender uses the same signaling and frame protocol as the app.
