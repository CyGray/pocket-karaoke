package com.cygray.pocketkaraoke;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioTimestamp;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Android's built-in AudioRecord and plain TCP: no WebView, ads, SDK, or third-party libraries.
 * 16-bit mono PCM is captured and sent to the paired Windows receiver in ~5 ms chunks without waiting for TCP in the capture thread.
 */
public final class MainActivity extends Activity {
    private static final int MIC_PERMISSION_REQUEST = 1001;
    private EditText hostField;
    private EditText portField;
    private EditText pinField;
    private TextView statusText;
    private Button connectButton;
    private Button disconnectButton;
    private Button shareDiagnostics;
    private CheckBox diagnostics;
    private static final int DIAGNOSTIC_HEADER_BYTES = 26;
    private volatile boolean streaming;
    private volatile Socket activeSocket;
    private Thread captureThread;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        int space = dp(18);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(space, dp(28), space, space);

        TextView title = new TextView(this);
        title.setText("Pocket Karaoke 🎤");
        title.setTextSize(27);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        layout.addView(title);

        TextView help = new TextView(this);
        help.setText("Turn your Android phone into a mic for your Windows PC.\n" +
            "Wi-Fi: enter laptop's local IP and launch receiver with --lan.\n" +
            "USB: run adb reverse tcp:8765 tcp:8765, then use 127.0.0.1.");
        help.setTextSize(14);
        help.setPadding(0, dp(12), 0, dp(14));
        layout.addView(help);

        hostField = field(layout, "Laptop IP or USB loopback", "127.0.0.1", false);
        portField = field(layout, "Port", "8765", true);
        pinField = field(layout, "6-digit pairing PIN (shown on laptop)", "", true);
        pinField.setInputType(InputType.TYPE_CLASS_NUMBER);
        hostField.setText(getPreferences(0).getString("last_host", "127.0.0.1"));

        connectButton = new Button(this);
        connectButton.setText("Connect microphone");
        layout.addView(connectButton);

        disconnectButton = new Button(this);
        disconnectButton.setText("Disconnect");
        disconnectButton.setEnabled(false);
        layout.addView(disconnectButton);

        diagnostics = new CheckBox(this);
        diagnostics.setText("Diagnostics (timings only, no recordings)");
        layout.addView(diagnostics);

        shareDiagnostics = new Button(this);
        shareDiagnostics.setText("Share latest mic diagnostics");
        shareDiagnostics.setEnabled(diagnosticFile().isFile());
        shareDiagnostics.setOnClickListener(v -> shareDiagnostics());
        layout.addView(shareDiagnostics);

        statusText = new TextView(this);
        statusText.setText("Disconnected");
        statusText.setTextSize(15);
        statusText.setPadding(0, dp(18), 0, 0);
        layout.addView(statusText);

        TextView note = new TextView(this);
        note.setText("Keep this app open while singing. Use your laptop speakers for both YouTube and your voice. " +
            "For the lowest delay, use USB and wired speakers. Start at a low volume to avoid feedback.");
        note.setTextSize(13);
        note.setPadding(0, dp(24), 0, 0);
        layout.addView(note);

        ScrollView scroller = new ScrollView(this);
        scroller.setFitsSystemWindows(true);
        scroller.addView(layout);
        setContentView(scroller);

        connectButton.setOnClickListener(v -> askPermissionAndConnect());
        disconnectButton.setOnClickListener(v -> stopStreaming());
    }

    private EditText field(LinearLayout layout, String label, String value, boolean digits) {
        TextView caption = new TextView(this);
        caption.setText(label);
        caption.setTextSize(14);
        layout.addView(caption);
        EditText edit = new EditText(this);
        edit.setSingleLine(true);
        edit.setText(value);
        edit.setTextSize(17);
        if (digits) {
            edit.setInputType(InputType.TYPE_CLASS_NUMBER);
        }
        layout.addView(edit);
        return edit;
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void askPermissionAndConnect() {
        if (Build.VERSION.SDK_INT >= 23 &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MIC_PERMISSION_REQUEST);
            return;
        }
        connect();
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == MIC_PERMISSION_REQUEST) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
                connect();
            } else {
                statusText.setText("Microphone permission is required.");
            }
        }
    }

    private void connect() {
        if (streaming) return;
        String host = hostField.getText().toString().trim();
        String pin = pinField.getText().toString().trim();
        int port;
        try {
            port = Integer.parseInt(portField.getText().toString().trim());
            if (port <= 0 || port > 65535 || host.isEmpty() || !pin.matches("[0-9]{6}")) {
                throw new IllegalArgumentException("Invalid connection settings");
            }
        } catch (RuntimeException e) {
            statusText.setText("Enter a host, valid port, and exactly 6 digits from your laptop.");
            return;
        }
        getPreferences(0).edit().putString("last_host", host).apply();

        streaming = true;
        connectButton.setEnabled(false);
        disconnectButton.setEnabled(true);
        statusText.setText("Connecting to " + host + ":" + port + " ...");

        boolean diagnosticMode = diagnostics.isChecked();
        diagnostics.setEnabled(false);
        captureThread = new Thread(() -> capture(host, port, pin, diagnosticMode), "karaoke-microphone");
        captureThread.start();
    }

    private java.io.File diagnosticFile() {
        return new java.io.File(getFilesDir(), "latest-mic-diagnostics.txt");
    }

    private void shareDiagnostics() {
        try {
            String report = new String(Files.readAllBytes(diagnosticFile().toPath()), StandardCharsets.UTF_8);
            Intent share = new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, "Pocket Karaoke Android diagnostics")
                .putExtra(Intent.EXTRA_TEXT, report);
            startActivity(Intent.createChooser(share, "Share mic diagnostics"));
        } catch (IOException e) {
            statusText.setText("No saved diagnostics yet. Connect with Diagnostics, then disconnect.");
        }
    }

    private void capture(String host, int port, String pin, boolean diagnosticMode) {
        AudioRecord recorder = null;
        Socket socket = new Socket();
        LatestMicFrame pending = null;
        String finished = "Disconnected";
        String reason = "disconnected";
        String id = diagnosticMode ? UUID.randomUUID().toString().replace("-", "").substring(0, 12) : "";
        MicReport report = diagnosticMode ? new MicReport(id) : null;
        try {
            // The permission can be revoked between pressing Connect and starting
            // the background capture thread. Check again immediately before AudioRecord.
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                throw new SecurityException("Microphone permission was revoked.");
            }
            // 48 kHz is preferred. Fall back to 44.1 kHz for older devices.
            // VOICE_PERFORMANCE (API 29+) requests Android's low-latency karaoke capture path.
            int[] sources = Build.VERSION.SDK_INT >= 29
                ? new int[]{MediaRecorder.AudioSource.VOICE_PERFORMANCE, MediaRecorder.AudioSource.MIC}
                : new int[]{MediaRecorder.AudioSource.MIC};
            int rate = 0;
            int frameBytes = 0;
            int selectedSource = 0;
            for (int source : sources) {
                for (int candidate : new int[]{48000, 44100}) {
                    int minBytes = AudioRecord.getMinBufferSize(
                        candidate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                    if (minBytes <= 0) continue;
                    int candidateFrame = (candidate / 200) * 2; // ~5 ms per packet
                    int recordBufferBytes = Math.max(minBytes, candidateFrame * 2);
                    AudioRecord attempt = new AudioRecord(
                        source,
                        candidate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        recordBufferBytes);
                    if (attempt.getState() == AudioRecord.STATE_INITIALIZED) {
                        selectedSource = source;
                        recorder = attempt;
                        rate = candidate;
                        frameBytes = candidateFrame;
                        break;
                    }
                    attempt.release();
                }
                if (recorder != null) break;
            }
            if (recorder == null) {
                throw new IOException("Could not initialize Android microphone.");
            }

            activeSocket = socket;
            socket.connect(new InetSocketAddress(host, port), 4000);
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(4000);
            // A small kernel send queue complements the small app queue.
            // The OS may apply a larger minimum.
            socket.setSendBufferSize(2048);
            OutputStream out = socket.getOutputStream();
            String handshake = diagnosticMode
                ? String.format(Locale.ROOT, "PKARAOKE/2 %s %d %s\n", pin, rate, id)
                : String.format(Locale.ROOT, "PKARAOKE/1 %s %d\n", pin, rate);
            long helloSent = System.nanoTime();
            out.write(handshake.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String response = readResponse(socket);
            int helloRttUs = (int)((System.nanoTime() - helloSent) / 1000L);
            if (!(diagnosticMode ? "OK2" : "OK").equals(response)) {
                if (diagnosticMode && "ERR FORMAT".equals(response)) {
                    throw new IOException("Update the Windows receiver before using diagnostics.");
                }
                if ("ERR DIAG".equals(response)) {
                    throw new IOException("Windows could not create its diagnostics file.");
                }
                if ("ERR AUTH".equals(response)) {
                    throw new IOException("Wrong pairing PIN. Recheck the code shown on laptop.");
                }
                if ("ERR BUSY".equals(response)) {
                    throw new IOException("A phone is already connected.");
                }
                throw new IOException("Receiver rejected connection: " + response);
            }

            // Recording only starts AFTER the server authenticates the pairing PIN.
            socket.setSoTimeout(0);
            if (!streaming) return;
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
            } catch (SecurityException ignored) {
                // Capture must still work when a device disallows audio priority.
            }
            recorder.startRecording();
            if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IOException("Android did not start microphone capture.");
            }
            AudioRecord liveRecorder = recorder;
            runOnUiThread(() -> {
                if (streaming) {
                    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    statusText.setText("🎤 Connected — microphone live (" +
                        liveRecorder.getSampleRate() + " Hz)" +
                        (diagnosticMode ? "\nDiagnostics active · " + id : ""));
                }
            });
            LatestMicFrame mailbox = new LatestMicFrame(frameBytes);
            pending = mailbox;
            AtomicReference<IOException> sendFailure = new AtomicReference<>();
            AtomicLong writingSince = new AtomicLong();
            int packetSize = frameBytes;
            final int prefix = diagnosticMode ? DIAGNOSTIC_HEADER_BYTES : 0;
            AtomicLong writeMaxUs = new AtomicLong();
            AtomicLong sentFrames = new AtomicLong();
            if (report != null) {
                report.line("sdk=" + Build.VERSION.SDK_INT + " model=" + Build.MODEL +
                    " source=" + (selectedSource == MediaRecorder.AudioSource.VOICE_PERFORMANCE ? "VOICE_PERFORMANCE" : "MIC") +
                    " source_hz=" + rate + " native_capture_buffer_frames=" + recorder.getBufferSizeInFrames() +
                    " app_packet_bytes=" + frameBytes + " tcp_send_buffer_bytes=" + socket.getSendBufferSize() +
                    " hello_rtt_us=" + helloRttUs + " mode=" + (host.equals("127.0.0.1") ? "usb" : "wifi"));
            }
            Thread sender = new Thread(() -> {
                byte[] packet = new byte[packetSize + prefix];
                ByteBuffer header = diagnosticMode ? ByteBuffer.wrap(packet) : null;
                LatestMicFrame.Metadata metadata = diagnosticMode ? new LatestMicFrame.Metadata() : null;
                try {
                    int count;
                    while ((count = mailbox.take(packet, prefix, metadata)) > 0) {
                        long writeStart = System.nanoTime();
                        if (header != null && metadata != null) {
                            header.clear();
                            header.putShort((short)count).putInt(metadata.sequence)
                                .putLong((metadata.capturedAt - helloSent) / 1000L)
                                .putLong((writeStart - helloSent) / 1000L).putInt(helloRttUs);
                        }
                        writingSince.set(writeStart);
                        try {
                            out.write(packet, 0, count + prefix);
                            if (diagnosticMode) {
                                sentFrames.addAndGet(count / 2);
                                writeMaxUs.accumulateAndGet((System.nanoTime() - writeStart) / 1000L, Math::max);
                            }
                        } finally {
                            writingSince.set(0L);
                        }
                    }
                } catch (IOException e) {
                    sendFailure.set(e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    sendFailure.set(new IOException("Microphone sender interrupted.", e));
                }
            }, "karaoke-mic-network");
            sender.start();
            byte[] frame = new byte[frameBytes];
            long framesRead = 0;
            long lastReport = System.nanoTime();
            long readMaxUs = 0;
            AudioTimestamp captureTimestamp = diagnosticMode ? new AudioTimestamp() : null;
            while (streaming) {
                long readStart = diagnosticMode ? System.nanoTime() : 0;
                int count = recorder.read(frame, 0, frame.length, AudioRecord.READ_BLOCKING);
                if (!streaming) break;
                if (count < 0) {
                    reason = "capture_error_" + count;
                    throw new IOException("Microphone capture failed: " + count);
                }
                IOException failure = sendFailure.get();
                if (failure != null) { reason = "send_error"; throw failure; }
                long start = writingSince.get();
                if (start != 0 && System.nanoTime() - start >= LatestMicFrame.STALLED_WRITE_NS) {
                    // An already blocked TCP write cannot safely be skipped mid-frame.
                    // Drop this connection (including unsent PCM) instead of replaying it.
                    try { socket.setSoLinger(true, 0); } catch (IOException ignored) { }
                    reason = "send_stalled";
                    throw new IOException("Connection too slow for live audio. Reconnect or use USB.");
                }
                // PCM16 uses complete two-byte samples.
                if (count >= 2) mailbox.offer(frame, count & ~1);
                if (report != null) {
                    long now = System.nanoTime();
                    framesRead += count / 2;
                    readMaxUs = Math.max(readMaxUs, (now - readStart) / 1000L);
                    if (now - lastReport >= 1_000_000_000L) {
                        String age = "NA";
                        if (recorder.getTimestamp(captureTimestamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                            double endNs = captureTimestamp.nanoTime +
                                (framesRead - captureTimestamp.framePosition) * 1_000_000_000.0 / rate;
                            long estimated = Math.round((now - endNs) / 1000.0);
                            if (estimated >= 0 && estimated < 5_000_000) age = Long.toString(estimated);
                        }
                        AudioDeviceInfo route = recorder.getRoutedDevice();
                        report.line("t_us=" + (now - helloSent) / 1000L + " route_type=" +
                            (route == null ? "NA" : route.getType()) + " read_frames_total=" + framesRead +
                            " sent_frames_total=" + sentFrames.get() + " read_block_max_us=" + readMaxUs +
                            " capture_age_est_us=" + age + " write_max_us=" + writeMaxUs.getAndSet(0) +
                            " overwritten_packets_total=" + mailbox.overwritten() + " expired_packets_total=" + mailbox.expired());
                        readMaxUs = 0;
                        lastReport = now;
                    }
                }
            }
        } catch (Exception e) {
            if (streaming) {
                if (reason.equals("disconnected")) reason = e.getClass().getSimpleName();
                finished = "Connection stopped: " + e.getMessage();
            }
        } finally {
            streaming = false;
            activeSocket = null;
            if (pending != null) pending.close();
            try { socket.close(); } catch (IOException ignored) { }
            if (recorder != null) {
                try {
                    if (recorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                        recorder.stop();
                    }
                } catch (IllegalStateException ignored) { }
                recorder.release();
            }
            if (report != null) {
                report.line("end=" + reason);
                try {
                    Files.write(diagnosticFile().toPath(), report.text().getBytes(StandardCharsets.UTF_8));
                } catch (IOException ignored) {
                    finished += "\nCould not save Android diagnostics.";
                }
            }
            String message = finished;
            runOnUiThread(() -> {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                statusText.setText(message);
                connectButton.setEnabled(true);
                disconnectButton.setEnabled(false);
                diagnostics.setEnabled(true);
                shareDiagnostics.setEnabled(diagnosticFile().isFile());
            });
        }
    }

    private String readResponse(Socket socket) throws IOException {
        BufferedInputStream in = new BufferedInputStream(socket.getInputStream(), 32);
        StringBuilder reply = new StringBuilder();
        for (int n = 0; n < 32; n++) {
            int byteValue = in.read();
            if (byteValue == -1 || byteValue == '\n') break;
            reply.append((char) byteValue);
        }
        return reply.toString().trim();
    }

    private void stopStreaming() {
        if (!streaming) return;
        streaming = false;
        Socket socket = activeSocket;
        if (socket != null) {
            try { socket.close(); } catch (IOException ignored) { }
        }
        statusText.setText("Stopping microphone ...");
    }

    @Override
    protected void onStop() {
        super.onStop();
        stopStreaming(); // privacy: stop recording when leaving the foreground
    }
}
