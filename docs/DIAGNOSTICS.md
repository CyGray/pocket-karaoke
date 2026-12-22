# Local microphone timing capture

Enable Diagnostics on the phone before connecting. Match the session ID in both reports. Android saves the last three minutes of the most recent run; Windows saves up to 30 minutes per session in %LOCALAPPDATA%\PocketKaraoke\diagnostics. Reports include the Android model and Windows endpoint name for comparison, no audio, credentials, network address or browser history. Nothing is uploaded automatically.

| Stage | Evidence |
| --- | --- |
| Android input | Capture source and route type, native buffer frames, estimated age at read completion, max read duration. Capture age can be NA when driver timestamps cannot be used. |
| Android app/TCP | Captured/sent frame totals, packet size, actual OS send buffer hint, maximum write time, overwritten/expired packets and disconnect/stall reason. |
| Transport | Sequence gaps, receive gap, Android queue wait and one-way transport interval. The interval includes OS queues and scheduling. |
| Windows receiver | Instantaneous queue depth in source frames, trimmed frames, underruns, callback lock misses. Depth is not measured residence for a specific sample. |
| Windows host | Endpoint, rate, format, chosen buffer, callback frames, stream errors and CPAL's estimated callback-to-device playback time. Driver or speaker processing may add more delay. |

## Protocol and timing

Protocol 1 remains unchanged when diagnostics are off. Protocol 2 uses the same PIN check; the hello adds a 12-digit random hex session ID and the response is OK2. Packets carry big-endian u16 PCM byte length, u32 sequence, u64 phone elapsed microseconds at queue entry, u64 phone elapsed microseconds at send, and u32 handshake RTT microseconds. PCM stays little-endian. Windows rejects malformed size/header values and reads the full frame across arbitrary TCP segment boundaries.

The phone's clock zero is just before the hello; the desktop's is just before the reply. Desktop elapsed minus phone send elapsed is the lower transport bound; add the observed hello RTT for the upper bound. Negative lower bounds are not negative latency. This assumes negligible clock drift; use a short sample and do not add the maxima of unrelated packets.

To measure actual acoustic latency, pause music and capture a tap and the amplified echo together on a second device, at low speaker volume. The app does not make or store this recording. Compare USB versus Wi-Fi or wired versus Bluetooth one at a time. The logs do not measure YouTube, browser audio routing or downstream speaker DSP.
