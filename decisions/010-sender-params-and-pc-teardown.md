# 010 — Sender parameters must be reset explicitly; PC teardown must release the media stack

**Status:** accepted (2026-12-10)
**Code:** `public/index.html` `applySenderLimitsOnce`, `removePeer`; `NativeWebRtcClient.close` / `dispose`; `NativeCallActivity.joinRoom` / `leaveCall`

## Problem

Two assumptions turned out to be false, and both are silent when wrong — the call
reads "connected" while behaving badly.

### 1. A reused sender keeps the previous share's encoding parameters

Unified Plan reuses transceivers and their `RTCRtpSender` objects across
renegotiations, and `setParameters()` writes stick to the encoding. The web
client sets screen-share-specific fields on a video sender:

```
maxBitrate, maxFramerate, scaleResolutionDownBy, degradationPreference
```

When the share stops and the same transceiver later carries the **camera**, those
values survive. A share started in `motion` mode (downscale to 720p,
`maintain-framerate`) therefore left the camera permanently downscaled and
frame-rate-priority, long after the share ended.

This is not theoretical: prod call-reports show 48% of video samples limited by
`bandwidth` with the encoder dropping to 318x180 while `availableOutgoingBitrate`
sits far above `CAMERA_MAX_BITRATE` — the cap was never the binding constraint,
the stale downscale was.

**Decision.** Every branch of `applySenderLimitsOnce` sets *all* the fields it
cares about, including resetting the ones it does not want to `undefined`/`1`.
Never rely on "the other branch will clean it up". `applySenderLimits` runs on
every `signalingState === 'stable'`, so the reset lands as soon as the share's
renegotiation settles.

### 2. `close()` is not teardown

`NativeWebRtcClient.close()` tears down peers, tracks and capture, but keeps the
`PeerConnectionFactory`, the `EglBase`, the `JavaAudioDeviceModule` and the three
`SurfaceViewRenderer`s. `dispose()` releases those too.

`joinRoom()` and `leaveCall()` used to call `close()`. Each join/leave therefore
leaked a full GL context and factory. On a device where the user joins and
leaves repeatedly this is unbounded; `SurfaceViewRenderer.release()` is also
required before the renderer can be `init()`ed again, so a leaked renderer
eventually breaks the *next* call rather than the current one.

**Decision.** Call `dispose()` whenever the client instance is being discarded
(`joinRoom` before replacing `rtc`, `leaveCall`, `onDestroy`). `close()` is only
for keeping the instance and starting over inside it. After `dispose()` the
instance is dead — the `rtc` field must be nulled in the same breath so a late
callback cannot touch it.

## Why not rely on the browser/WebRTC to clean up

Both failure modes are invisible from the app's point of view: no error, no
state change, `connectionState` stays `connected`. Anything that has to be
inferred from "the video looks bad" or "the third call fails" is a bug that
survives months. Explicit reset and explicit release are cheap and testable.

## Verification

- Web: start a `motion` screen share, stop it, turn the camera on; the camera
  sender's `getParameters().encodings[0]` must have no `scaleResolutionDownBy`
  and no `degradationPreference`. `vOut` `res` should return to ~1280x720.
- Android: join → leave → join twice; `dumpsys meminfo` should not grow by a
  GL context per cycle, and the second call must render (proves the renderer
  was released and re-initialised).
- `tools/negotiation-repro.mjs` covers the web negotiation paths
  (`setup`, `join-during-share`); Android still needs manual scenario 7.
