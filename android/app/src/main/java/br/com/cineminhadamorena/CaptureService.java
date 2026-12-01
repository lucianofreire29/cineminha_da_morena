package br.com.cineminhadamorena;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;
import org.webrtc.AudioSource;
import org.webrtc.AudioTrack;
import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RTCStats;
import org.webrtc.RTCStatsReport;
import org.webrtc.RtpParameters;
import org.webrtc.RtpSender;
import org.webrtc.ScreenCapturerAndroid;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.SoftwareVideoDecoderFactory;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoFrame;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;
import org.webrtc.audio.JavaAudioDeviceModule;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

public final class CaptureService extends Service {
    static final String EXTRA_PROJECTION = "capturePermission";
    private static final String STOP = "br.com.cineminhadamorena.STOP";
    private static final String CHANNEL = "active_session";
    private static final int NOTIFICATION_ID = 1;
    private static final String TAG = "Cineminha";
    private static final int MAX_LONG_EDGE = 1280;
    private static final int MAX_SHORT_EDGE = 720;
    private static final int CAPTURE_FPS = 60;
    private static final int START_BITRATE = 2_800_000;
    private static final int MAX_VIDEO_BITRATE = 8_000_000;
    private static final int VIDEO_SAMPLE_INTERVAL_MS = 2000;
    private static final String VIDEO_STATS_CHANNEL = "cineminha-video-stats";

    record SessionState(boolean active, boolean failure, String invitation, String message) {}
    static SessionState state = new SessionState(false, false, null, "Pronto para criar uma sessão privada.");
    static Runnable listener;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicLong capturedFrames = new AtomicLong();
    private Room room;
    private boolean stopping;
    private String error;
    private EglBase egl;
    private SurfaceTextureHelper texture;
    private ScreenCapturerAndroid capturer;
    private VideoSource videoSource;
    private VideoTrack videoTrack;
    private AudioSource audioSource;
    private AudioTrack audioTrack;
    private JavaAudioDeviceModule audioModule;
    private volatile PlaybackAudio playbackAudio;
    private PeerConnectionFactory factory;
    private OkHttpClient http;
    private WebSocket socket;
    private boolean registered;
    private Connection viewer;
    private int captureWidth;
    private int captureHeight;

    private final Runnable heartbeat = new Runnable() {
        @Override
        public void run() {
            if (stopping) return;
            signal("HEARTBEAT", null);
            main.postDelayed(this, 5000);
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (room != null) return START_NOT_STICKY;

        Intent grant = Build.VERSION.SDK_INT >= 33
                ? intent.getParcelableExtra(EXTRA_PROJECTION, Intent.class)
                : intent.getParcelableExtra(EXTRA_PROJECTION);
        if (grant == null) {
            fail("Solicite novamente a permissão de compartilhamento.");
            return START_NOT_STICKY;
        }

        try {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            room = new Room();
            publish(true, null, "Preparando sua sessão…");
            startCapture(grant);
            http = new OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build();
            connectSignaling();
            main.postDelayed(heartbeat, 5000);
        } catch (RuntimeException | LinkageError failure) {
            Log.e(TAG, "Could not initialize screen sharing", failure);
            fail("Não foi possível iniciar a captura. Abra o app e tente novamente.");
        }
        return START_NOT_STICKY;
    }

    private Notification notification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "Transmissão", NotificationManager.IMPORTANCE_LOW));
        int pendingFlags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), pendingFlags);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, CaptureService.class).setAction(STOP), pendingFlags);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("Cineminha da Morena")
                .setContentText("Compartilhamento de tela ativo")
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "Encerrar", stop).build())
                .setOngoing(true)
                .build();
    }

    private void startCapture(Intent grant) {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(this)
                .createInitializationOptions());
        egl = EglBase.create();
        // Without a microphone read, WebRTC relies on this callback to pace each 10 ms block.
        AudioFramePacer audioPacer = new AudioFramePacer(System::nanoTime,
                nanos -> SystemClock.sleep((nanos + 999_999L) / 1_000_000L));
        audioModule = JavaAudioDeviceModule.builder(this)
                .setInputSampleRate(PlaybackAudio.SAMPLE_RATE)
                .setUseStereoInput(true)
                .setUseHardwareAcousticEchoCanceler(false)
                .setUseHardwareNoiseSuppressor(false)
                .setAudioRecordStateCallback(new JavaAudioDeviceModule.AudioRecordStateCallback() {
                    @Override
                    public void onWebRtcAudioRecordStart() {
                        // Keep the capture queue empty until the audio sender is ready.
                        PlaybackAudio source = playbackAudio;
                        if (source != null) source.start();
                    }

                    @Override
                    public void onWebRtcAudioRecordStop() {
                        PlaybackAudio source = playbackAudio;
                        if (source != null) source.stop();
                    }
                })
                .setAudioBufferCallback((buffer, encoding, channels, rate, bytes, timestamp) -> {
                    long frameTime = audioPacer.awaitFrame();
                    PlaybackAudio source = playbackAudio;
                    if (source != null) source.fill(buffer, encoding, channels, rate);
                    return timestamp == 0 ? frameTime : timestamp;
                })
                .createAudioDeviceModule();
        // The WebRTC audio source receives PCM from playback capture, without starting the microphone.
        audioModule.setAudioRecordEnabled(false);
        factory = PeerConnectionFactory.builder()
                .setAudioDeviceModule(audioModule)
                .setVideoEncoderFactory(new DefaultVideoEncoderFactory(egl.getEglBaseContext(), false, false))
                .setVideoDecoderFactory(new SoftwareVideoDecoderFactory())
                .createPeerConnectionFactory();
        texture = SurfaceTextureHelper.create("CineminhaCapture", egl.getEglBaseContext());
        // The shared content is motion video. WebRTC disables quality scaling in its screen mode.
        videoSource = factory.createVideoSource(false);
        capturer = new ScreenCapturerAndroid(grant, new MediaProjection.Callback() {
            @Override
            public void onStop() {
                main.post(() -> stopSelf());
            }

            @Override
            public void onCapturedContentResize(int width, int height) {
                main.post(() -> resize(width, height));
            }
        }) {
            @Override
            public void onFrame(VideoFrame frame) {
                capturedFrames.incrementAndGet();
                super.onFrame(frame);
            }
        };
        capturer.initialize(texture, this, videoSource.getCapturerObserver());
        DisplayMetrics display = getResources().getDisplayMetrics();
        int[] size = captureSize(display.widthPixels, display.heightPixels);
        captureWidth = size[0];
        captureHeight = size[1];
        capturer.startCapture(captureWidth, captureHeight, CAPTURE_FPS);
        videoSource.adaptOutputFormat(captureWidth, captureHeight, CAPTURE_FPS);
        videoTrack = factory.createVideoTrack("screen", videoSource);
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            playbackAudio = PlaybackAudio.open(capturer.getMediaProjection());
            if (playbackAudio != null) {
                MediaConstraints constraints = new MediaConstraints();
                for (String feature : List.of("googEchoCancellation", "googAutoGainControl",
                        "googNoiseSuppression", "googHighpassFilter")) {
                    constraints.optional.add(new MediaConstraints.KeyValuePair(feature, "false"));
                }
                audioSource = factory.createAudioSource(constraints);
                audioTrack = factory.createAudioTrack("playback", audioSource);
            }
        }
    }

    @Override
    public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        if (Build.VERSION.SDK_INT < 34) {
            DisplayMetrics display = getResources().getDisplayMetrics();
            resize(display.widthPixels, display.heightPixels);
        }
    }

    private void resize(int width, int height) {
        if (stopping || capturer == null || width <= 0 || height <= 0) return;
        int[] size = captureSize(width, height);
        if (size[0] == captureWidth && size[1] == captureHeight) return;
        try {
            capturer.changeCaptureFormat(size[0], size[1], CAPTURE_FPS);
            videoSource.adaptOutputFormat(size[0], size[1], CAPTURE_FPS);
            captureWidth = size[0];
            captureHeight = size[1];
        } catch (RuntimeException failure) {
            Log.e(TAG, "Could not resize screen capture", failure);
            fail("A captura foi interrompida ao mudar a tela. Inicie outra sessão.");
        }
    }

    private int[] captureSize(int width, int height) {
        double longEdgeScale = (double) MAX_LONG_EDGE / Math.max(width, height);
        double shortEdgeScale = (double) MAX_SHORT_EDGE / Math.min(width, height);
        double scale = Math.min(1.0, Math.min(longEdgeScale, shortEdgeScale));
        return new int[]{Math.max(2, (int) (width * scale) & ~1),
                         Math.max(2, (int) (height * scale) & ~1)};
    }

    private void connectSignaling() {
        if (stopping || socket != null) return;
        HttpUrl url = new HttpUrl.Builder().scheme("https").host("0.peerjs.com")
                .addPathSegment("peerjs")
                .addQueryParameter("key", "peerjs")
                .addQueryParameter("id", room.host)
                .addQueryParameter("token", room.socketToken)
                .addQueryParameter("version", "1.5.5")
                .build();
        socket = http.newWebSocket(new Request.Builder().url(url).build(), new WebSocketListener() {
            @Override
            public void onMessage(WebSocket origin, String text) {
                main.post(() -> {
                    if (origin != socket || stopping) return;
                    try {
                        handleSignal(new JSONObject(text));
                    } catch (JSONException malformed) {
                        Log.d(TAG, "Ignoring invalid signaling message");
                    } catch (RuntimeException failure) {
                        Log.e(TAG, "Could not negotiate screen sharing", failure);
                        fail("A conexão de vídeo foi interrompida. Inicie outra sessão.");
                    }
                });
            }

            @Override
            public void onClosed(WebSocket origin, int code, String reason) {
                main.post(() -> reconnect(origin));
            }

            @Override
            public void onClosing(WebSocket origin, int code, String reason) {
                origin.close(1000, null);
            }

            @Override
            public void onFailure(WebSocket origin, Throwable failure, Response response) {
                main.post(() -> reconnect(origin));
            }
        });
        WebSocket opening = socket;
        main.postDelayed(() -> {
            if (opening == socket && !registered) reconnect(opening);
        }, 12000);
    }

    private void reconnect(WebSocket origin) {
        if (stopping || origin != socket) return;
        socket = null;
        registered = false;
        origin.cancel();
        if (!viewerConnected()) {
            closeViewer();
            publish(true, room.invitation(), "Reconectando ao servidor…");
        }
        main.postDelayed(this::connectSignaling, 3000);
    }

    private void handleSignal(JSONObject message) throws JSONException {
        String type = message.optString("type");
        if ("OPEN".equals(type)) {
            registered = true;
            if (viewer == null) waiting();
            return;
        }
        if ("ERROR".equals(type) || "ID-TAKEN".equals(type)) {
            reconnect(socket);
            return;
        }
        if (!registered || !room.viewer.equals(message.optString("src"))) return;
        JSONObject payload = message.optJSONObject("payload");
        if ("LEAVE".equals(type)) {
            String endedConnection = payload == null ? "" : payload.optString("connectionId");
            if (viewer != null && (viewer.id.equals(endedConnection)
                    || (endedConnection.isEmpty() && !viewerConnected()))) {
                closeViewer();
                waiting();
            }
            return;
        }
        if (payload == null) return;
        String id = payload.optString("connectionId");
        if ("OFFER".equals(type) && id.matches("mc-[0-9a-f]{32}")) {
            JSONObject sdp = payload.getJSONObject("sdp");
            if ("offer".equals(sdp.optString("type"))) openViewer(id, sdp.getString("sdp"));
        } else if ("CANDIDATE".equals(type) && viewer != null && viewer.id.equals(id)) {
            JSONObject data = payload.getJSONObject("candidate");
            IceCandidate candidate = new IceCandidate(data.optString("sdpMid", null),
                    data.getInt("sdpMLineIndex"), data.getString("candidate"));
            if (viewer.remoteSet) viewer.peer.addIceCandidate(candidate);
            else if (viewer.pending.size() < 128) viewer.pending.add(candidate);
        }
    }

    private void openViewer(String id, String offer) {
        closeViewer();
        Connection next = new Connection(id);
        viewer = next;
        PeerConnection.RTCConfiguration settings = new PeerConnection.RTCConfiguration(List.of(
                PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
                PeerConnection.IceServer.builder(List.of("turn:eu-0.turn.peerjs.com:3478",
                                "turn:us-0.turn.peerjs.com:3478", "turn:us-0.turn.peerjs.com:3478?transport=tcp"))
                        .setUsername("peerjs").setPassword("peerjsp").createIceServer()
        ));
        settings.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        settings.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE;
        next.peer = factory.createPeerConnection(settings, next);
        if (next.peer == null) {
            badViewer(next);
            return;
        }
        next.peer.setAudioPlayout(false);
        next.peer.setBitrate(null, START_BITRATE, null);
        RtpSender sender = next.peer.addTrack(videoTrack, List.of("cineminha"));
        next.videoSender = sender;
        if (sender != null) {
            RtpParameters parameters = sender.getParameters();
            parameters.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE;
            for (RtpParameters.Encoding encoding : parameters.encodings) {
                encoding.maxBitrateBps = MAX_VIDEO_BITRATE;
                encoding.maxFramerate = CAPTURE_FPS;
            }
            sender.setParameters(parameters);
        }
        if (audioTrack != null) next.peer.addTrack(audioTrack, List.of("cineminha"));
        publish(true, room.invitation(), "Conectando à pessoa convidada…");
        next.peer.setRemoteDescription(new DescriptionCallback(next) {
            @Override
            public void onSetSuccess() {
                main.post(() -> {
                    if (viewer != next) return;
                    next.remoteSet = true;
                    for (IceCandidate candidate : next.pending) next.peer.addIceCandidate(candidate);
                    next.pending.clear();
                    next.peer.createAnswer(new DescriptionCallback(next) {
                        @Override
                        public void onCreateSuccess(SessionDescription answer) {
                            main.post(() -> setAnswer(next, answer));
                        }
                    }, new MediaConstraints());
                });
            }
        }, new SessionDescription(SessionDescription.Type.OFFER, offer));
        main.postDelayed(() -> {
            if (viewer == next && next.peer.connectionState() != PeerConnection.PeerConnectionState.CONNECTED) {
                badViewer(next);
            }
        }, 27000);
    }

    private void setAnswer(Connection next, SessionDescription answer) {
        if (viewer != next) return;
        next.peer.setLocalDescription(new DescriptionCallback(next) {
            @Override
            public void onSetSuccess() {
                main.post(() -> {
                    if (viewer != next) return;
                    JSONObject sdp = json("type", "answer", "sdp", answer.description);
                    signal("ANSWER", json("type", "media", "connectionId", next.id, "sdp", sdp));
                });
            }
        }, answer);
    }

    private void sampleVideo(Connection connection) {
        if (stopping || viewer != connection) return;
        if (!viewerConnected()) {
            main.postDelayed(() -> sampleVideo(connection), VIDEO_SAMPLE_INTERVAL_MS);
            return;
        }
        connection.peer.getStats(connection.videoSender,
                report -> main.post(() -> adjustVideo(connection, report)));
    }

    private void adjustVideo(Connection connection, RTCStatsReport report) {
        if (stopping || viewer != connection) return;
        if (viewerConnected()) {
            Map<String, RTCStats> stats = report.getStatsMap();
            double sentFps = Double.NaN;
            for (RTCStats outbound : stats.values()) {
                Map<String, Object> values = outbound.getMembers();
                if (!"outbound-rtp".equals(outbound.getType()) || !values.containsKey("framesSent")) continue;

                RTCStats source = stats.get(values.get("mediaSourceId"));
                double sourceFps = source == null ? Double.NaN : statNumber(source.getMembers().get("framesPerSecond"));
                sentFps = measuredFrameRate(outbound, connection.previousOutbound);
                connection.previousOutbound = outbound;
                double scale = connection.videoStability.observe(sentFps, sourceFps, values.get("qualityLimitationReason"));
                if (scale > 0) {
                    RtpParameters parameters = connection.videoSender.getParameters();
                    for (RtpParameters.Encoding encoding : parameters.encodings) {
                        encoding.scaleResolutionDownBy = scale;
                    }
                    if (!connection.videoSender.setParameters(parameters)) {
                        Log.w(TAG, "WebRTC did not accept the lower video resolution");
                    }
                }
                break;
            }
            connection.sendVideoStats(sentFps);
        }
        main.postDelayed(() -> sampleVideo(connection), VIDEO_SAMPLE_INTERVAL_MS);
    }

    private static double measuredFrameRate(RTCStats current, RTCStats previous) {
        if (previous != null && current.getId().equals(previous.getId())) {
            double elapsed = current.getTimestampUs() - previous.getTimestampUs();
            double frames = statNumber(current.getMembers().get("framesSent"))
                    - statNumber(previous.getMembers().get("framesSent"));
            if (elapsed > 0 && frames >= 0) return frames * 1_000_000 / elapsed;
        }
        return statNumber(current.getMembers().get("framesPerSecond"));
    }

    private static double statNumber(Object value) {
        return value instanceof Number number ? number.doubleValue() : Double.NaN;
    }

    private void waiting() {
        String message = audioTrack == null
                ? "Sala pronta, sem áudio. Envie o convite para assistir."
                : "Sala pronta. Envie o convite para assistir.";
        publish(true, room.invitation(), message);
    }

    private void badViewer(Connection connection) {
        if (viewer != connection) return;
        signal("LEAVE", json("type", "media", "connectionId", connection.id));
        closeViewer();
        waiting();
    }

    private void closeViewer() {
        Connection old = viewer;
        viewer = null;
        if (old == null) return;
        if (old.videoStats != null) {
            old.videoStats.close();
            old.videoStats.dispose();
        }
        if (old.peer != null) old.peer.dispose();
    }

    private boolean viewerConnected() {
        return viewer != null && viewer.peer != null
                && viewer.peer.connectionState() == PeerConnection.PeerConnectionState.CONNECTED;
    }

    private void signal(String type, JSONObject payload) {
        if (socket == null) return;
        JSONObject message = payload == null
                ? json("type", type)
                : json("type", type, "dst", room.viewer, "payload", payload);
        socket.send(message.toString());
    }

    private static JSONObject json(Object... pairs) {
        JSONObject result = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) {
                result.put((String) pairs[i], pairs[i + 1]);
            }
            return result;
        } catch (JSONException impossible) {
            throw new IllegalArgumentException(impossible);
        }
    }

    private void publish(boolean active, String invitation, String message) {
        state = new SessionState(active, error != null, invitation, message);
        if (listener != null) listener.run();
    }

    private void fail(String message) {
        error = message;
        publish(false, null, message);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        stopping = true;
        main.removeCallbacksAndMessages(null);
        if (viewer != null) signal("LEAVE", json("type", "media", "connectionId", viewer.id));
        if (socket != null) {
            socket.close(1000, "session ended");
            socket = null;
        }
        closeViewer();
        if (capturer != null) {
            try {
                capturer.stopCapture();
            } catch (RuntimeException ignored) {
                // Projection may already have been revoked by Android.
            }
            capturer.dispose();
        }
        if (videoTrack != null) videoTrack.dispose();
        if (audioTrack != null) audioTrack.dispose();
        if (videoSource != null) videoSource.dispose();
        if (audioSource != null) audioSource.dispose();
        if (texture != null) texture.dispose();
        if (factory != null) factory.dispose();
        if (audioModule != null) audioModule.release();
        if (playbackAudio != null) playbackAudio.close();
        if (egl != null) egl.release();
        stopForeground(STOP_FOREGROUND_REMOVE);
        publish(false, null, error == null ? "Sessão encerrada. Você pode iniciar outra." : error);
        super.onDestroy();
    }

    private class DescriptionCallback implements SdpObserver {
        private final Connection connection;

        DescriptionCallback(Connection connection) {
            this.connection = connection;
        }

        @Override public void onCreateSuccess(SessionDescription value) {}
        @Override public void onSetSuccess() {}
        @Override public void onCreateFailure(String message) { main.post(() -> badViewer(connection)); }
        @Override public void onSetFailure(String message) { main.post(() -> badViewer(connection)); }
    }

    private final class Connection implements PeerConnection.Observer {
        final String id;
        final List<IceCandidate> pending = new ArrayList<>();
        final VideoStability videoStability = new VideoStability(CAPTURE_FPS);
        PeerConnection peer;
        RtpSender videoSender;
        RTCStats previousOutbound;
        DataChannel videoStats;
        long lastCaptureTime = System.nanoTime();
        long lastFrameCount = capturedFrames.get();
        boolean videoMonitorStarted;
        boolean remoteSet;

        Connection(String id) {
            this.id = id;
        }

        void sendVideoStats(double sentFps) {
            long now = System.nanoTime();
            long frames = capturedFrames.get();
            double captureFps = (frames - lastFrameCount) * 1_000_000_000.0 / (now - lastCaptureTime);
            lastCaptureTime = now;
            lastFrameCount = frames;

            if (videoStats == null || videoStats.state() != DataChannel.State.OPEN) return;
            JSONObject report = json("captureFps", Math.round(captureFps),
                    "sentFps", Double.isFinite(sentFps) ? Math.round(sentFps) : JSONObject.NULL);
            ByteBuffer data = ByteBuffer.wrap(report.toString().getBytes(StandardCharsets.UTF_8));
            videoStats.send(new DataChannel.Buffer(data, false));
        }

        @Override
        public void onIceCandidate(IceCandidate candidate) {
            main.post(() -> {
                if (viewer != this) return;
                JSONObject data = json("sdpMid", candidate.sdpMid, "sdpMLineIndex", candidate.sdpMLineIndex,
                        "candidate", candidate.sdp);
                signal("CANDIDATE", json("type", "media", "connectionId", id, "candidate", data));
            });
        }

        @Override
        public void onConnectionChange(PeerConnection.PeerConnectionState connectionState) {
            main.post(() -> {
                if (viewer != this) return;
                if (connectionState == PeerConnection.PeerConnectionState.CONNECTED) {
                    if (videoSender != null && !videoMonitorStarted) {
                        videoMonitorStarted = true;
                        main.postDelayed(() -> sampleVideo(this), VIDEO_SAMPLE_INTERVAL_MS);
                    }
                    publish(true, room.invitation(), audioTrack == null
                            ? "Transmitindo a tela sem áudio."
                            : "Transmitindo para a pessoa convidada.");
                } else if (connectionState == PeerConnection.PeerConnectionState.FAILED) {
                    badViewer(this);
                } else if (connectionState == PeerConnection.PeerConnectionState.DISCONNECTED) {
                    main.postDelayed(() -> {
                        if (viewer == this && peer.connectionState() == PeerConnection.PeerConnectionState.DISCONNECTED) {
                            badViewer(this);
                        }
                    }, 8000);
                }
            });
        }

        @Override public void onSignalingChange(PeerConnection.SignalingState value) {}
        @Override public void onIceConnectionChange(PeerConnection.IceConnectionState value) {}
        @Override public void onIceConnectionReceivingChange(boolean value) {}
        @Override public void onIceGatheringChange(PeerConnection.IceGatheringState value) {}
        @Override public void onIceCandidatesRemoved(IceCandidate[] values) {}
        @Override public void onAddStream(MediaStream stream) {}
        @Override public void onRemoveStream(MediaStream stream) {}
        @Override
        public void onDataChannel(DataChannel channel) {
            main.post(() -> {
                if (viewer == this && videoStats == null && VIDEO_STATS_CHANNEL.equals(channel.label())) {
                    videoStats = channel;
                } else {
                    channel.close();
                    channel.dispose();
                }
            });
        }
        @Override public void onRenegotiationNeeded() {}
    }
}
