# CarPlay freeze fix — task 6

## What changed

- The previous host serialized the render coordinator under a lock that was also taken by Activity/TextureView callbacks. A synchronous OEM `notifyMainSurfaceAttached` / `notifyMainSurfaceDetached` could therefore keep the host lock across a remote EGL operation, while `onPause` and surface destruction waited for that lock on the platform thread. This is a concrete UI-hang path in the code; the supplied 10.12 logs contain no CarPlay records, so they do not establish that it was the observed runtime cause.
- CarPlay coordinator/service state is now owned by `CarplayHost`. OEM AIDL remains synchronous because the OEM-generated Binder Stub expects a reply, but no render transaction runs on the main looper or while the short Surface handoff lock is held. Lifecycle gates are changed immediately and reconciliation is queued on the host thread. A slow transaction produces a `CARPLAY_TIMEOUT` record without blocking Activity callbacks.
- On `onSurfaceTextureDestroyed`, CarPlay returns `false` so TextureView does not release its `SurfaceTexture` early. The old `Surface` and retained `SurfaceTexture` are retired on the main looper only after the ordered detach. This preserves detach-before-release without remote IPC in the TextureView callback; stale destroy callbacks cannot invalidate a newer surface.
- Bind and reconnect failures now have explicit timeouts and bounded increasing retry delays (1, 2, 5, 10, then 30 seconds). Remote failures invalidate the old binding and schedule a fresh bind.
- The blind periodic heartbeat remains disabled. Instead, an active session is watched for frame progress: after 15 seconds without the first frame, or 5 seconds after frame progress stops, recovery escalates from same-surface refresh to detach/attach takeover and then a rebind. A healthy new frame resets escalation. The watchdog is gated on the OEM session being known connected and the normal render gates being open.

## Structured log markers

Use `adb logcat -v threadtime -s CarplaySurfaceHost ProjectionPresence` and retain the full interval around a pause, reconnect, or reported freeze.

- `CARPLAY_CONNECT`: bind request/result, service generation, timeout and retry delay.
- `CARPLAY_DISCONNECT`: service/session loss, unbind, and detach RPC start/end.
- `CARPLAY_ATTACH`: policy decision, attach RPC duration, startup repair, manual refresh and recovery action.
- `CARPLAY_ERROR`: bind, Binder, invalid surface/buffer, status-publication and render failures.
- `CARPLAY_TIMEOUT`: connect/reconnect, slow AIDL call, pause reconciliation queue, and frame-stall detection.
- `CARPLAY_SESSION`: OEM `isConnected()` / broadcast transitions, plus the render host's session view.
- `CARPLAY_SURFACE`: SurfaceTexture availability, geometry, readiness, generation, destroy, detach retirement and release. After an automatic frame-watchdog or session-resume refresh, the first subsequent current-SurfaceTexture `onSurfaceTextureUpdated` callback emits exactly one `state=frame_resumed` record; stale-surface callbacks and ordinary frames are not logged. If recovery escalates before a frame arrives, the newest action replaces the earlier pending marker.

Expected recovery sequence after a render stall is one of:

```text
CARPLAY_TIMEOUT phase=frame_stall ... recovery=refresh
CARPLAY_ATTACH phase=frame_recovery action=same_surface_refresh
CARPLAY_SURFACE state=frame_resumed recovery=same_surface_refresh elapsed_ms=... recovery_surface_generation=... observed_surface_generation=... source=texture_updated
```

If frames still do not resume, recovery escalates:

```text
CARPLAY_TIMEOUT phase=frame_stall ... recovery=take_over
CARPLAY_ATTACH phase=frame_recovery action=renderer_takeover
CARPLAY_SURFACE state=frame_resumed recovery=renderer_takeover elapsed_ms=... recovery_surface_generation=... observed_surface_generation=... source=texture_updated
```

A rate-limited binder rebind is the final escalation if the session remains connected but frames remain absent; its resumed-frame record has `recovery=binder_rebind`.

## Validation status

- Added JVM tests for the frame-stall gates, escalation/cooldown/reset behavior, detach-before-attach recovery, and one-shot frame-resume marker semantics. An isolated Kotlin/JVM harness compiled the CarPlay coordinator/host against minimal Android/AIDL stubs and passed all 15 targeted tests.
- `./gradlew :app:testDebugUnitTest --no-daemon` was also attempted, but Gradle stopped during Android project configuration: this workspace has no Android platform SDK (`local.properties` points to a missing SDK). No full Android build or head-unit runtime test was possible here.
- Before calling the freeze resolved on-device, install the build on the head unit, verify pause/resume and phone disconnect/reconnect, then capture the markers above. In particular, confirm that `activity_paused` reconciliation does not wait for a slow OEM transaction and that a fresh `CARPLAY_SURFACE` frame follows any automatic recovery.
