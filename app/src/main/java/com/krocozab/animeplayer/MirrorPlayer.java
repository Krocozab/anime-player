package com.krocozab.animeplayer;

import android.content.Context;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.net.Uri;
import android.os.Build;
import android.view.Surface;
import android.view.TextureView;

/**
 * Плеер на TextureView + MediaPlayer.
 * Позволяет зеркалить картинку по горизонтали (TextureView.setTransform),
 * чего нельзя надёжно сделать на SurfaceView/VideoView.
 * Сам запрашивает аудиофокус и приглушается/встаёт на паузу, когда фокус забирают.
 */
public class MirrorPlayer implements TextureView.SurfaceTextureListener {

    public interface Listener {
        void onPrepared(int durationMs);
        void onCompletion();
        void onError();
        /** Плеер сам изменил состояние (например, потерял аудиофокус). */
        default void onPlayStateChanged(boolean playing) { }
    }

    private static final float DUCK_VOLUME = 0.2f;

    private final TextureView view;
    private final Context context;
    private final AudioManager audioManager;
    private Listener listener;

    private MediaPlayer player;
    private Surface surface;
    private Uri pendingUri;
    private int pendingSeek = 0;
    /** Был seek в состоянии паузы: позиция в MediaPlayer могла встать на ключевой кадр до цели. */
    private boolean seekPending = false;
    private boolean prepared = false;
    private boolean playWhenReady = false;
    private boolean mirror = false;
    private int videoW = 0, videoH = 0;

    private AudioFocusRequest focusRequest;
    private boolean hasAudioFocus = false;
    private boolean resumeOnFocusGain = false;
    private boolean ducked = false;

    private final AudioManager.OnAudioFocusChangeListener focusListener = focusChange -> {
        try { onFocusChanged(focusChange); } catch (Exception ignored) { }
    };

    public MirrorPlayer(TextureView view) {
        this.view = view;
        this.context = view.getContext();
        this.audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        view.setSurfaceTextureListener(this);
    }

    public void setListener(Listener l) { listener = l; }

    public void setMirror(boolean on) {
        mirror = on;
        applyTransform();
    }

    public boolean isMirror() { return mirror; }

    /** Открыть видео с позиции seekMs и начать воспроизведение после подготовки. */
    public void open(Uri uri, int seekMs) {
        open(uri, seekMs, true);
    }

    /** Открыть видео с позиции seekMs; play=false — подготовиться и встать на паузе. */
    public void open(Uri uri, int seekMs, boolean play) {
        pendingUri = uri;
        pendingSeek = Math.max(0, seekMs);
        playWhenReady = play;
        openIfReady();
    }

    private void openIfReady() {
        if (pendingUri == null) return;
        SurfaceTexture st = view.getSurfaceTexture();
        if (st == null) return;
        releasePlayer();
        try {
            surface = new Surface(st);
            player = new MediaPlayer();
            player.setSurface(surface);
            player.setDataSource(context, pendingUri);
            player.setOnPreparedListener(mp -> {
                try {
                    prepared = true;
                    videoW = mp.getVideoWidth();
                    videoH = mp.getVideoHeight();
                    applyTransform();
                    if (pendingSeek > 0) {
                        seekPending = true;
                        try { mp.seekTo(pendingSeek); } catch (Exception ignored) { }
                    }
                    if (playWhenReady && requestFocus()) {
                        try {
                            mp.start();
                            if (seekPending) {
                                // В состоянии Prepared seek мог встать на ключевой кадр до цели;
                                // повторяем его уже во время воспроизведения.
                                mp.seekTo(pendingSeek);
                                seekPending = false;
                            }
                        } catch (Exception ignored) { }
                    }
                    if (listener != null) listener.onPrepared(mp.getDuration());
                } catch (Exception ignored) { }
            });
            player.setOnCompletionListener(mp -> {
                if (listener != null) listener.onCompletion();
            });
            player.setOnErrorListener((mp, what, extra) -> {
                prepared = false;
                if (listener != null) listener.onError();
                return true;
            });
            player.setOnVideoSizeChangedListener((mp, w, h) -> {
                videoW = w;
                videoH = h;
                applyTransform();
            });
            player.prepareAsync();
        } catch (Exception e) {
            if (listener != null) listener.onError();
        }
    }

    /**
     * Вызывать методы MediaPlayer (getDuration, getPosition, seekTo, isPlaying, …) до onPrepared
     * нельзя: в неподходящем состоянии нативный MediaPlayer шлёт onError(-38, 0).
     * Поэтому все такие вызовы спрятаны за флагом prepared.
     */

    /** Начать (или продолжить) воспроизведение. */
    public void start() {
        if (pendingUri == null) return;
        playWhenReady = true;
        if (!requestFocus()) return;
        if (prepared) {
            try {
                if (player != null && !player.isPlaying()) {
                    player.start();
                    if (seekPending) {
                        // На части устройств seek на паузе встаёт на ключевой кадр перед целью,
                        // поэтому повторяем seek уже в состоянии воспроизведения.
                        player.seekTo(pendingSeek);
                        seekPending = false;
                    }
                }
            } catch (Exception ignored) { }
        }
    }

    /** Пауза по инициативе пользователя или системы. */
    public void pause() {
        playWhenReady = false;
        pendingSeek = getPosition();
        pauseInternal();
        abandonFocus();
    }

    private void pauseInternal() {
        resumeOnFocusGain = false;
        if (ducked) {
            ducked = false;
            applyVolume(1f);
        }
        if (!prepared) return;
        try { if (player != null && player.isPlaying()) player.pause(); } catch (Exception ignored) { }
    }

    public void seekTo(int ms) {
        pendingSeek = Math.max(0, ms);
        if (!prepared) return;
        try {
            if (player != null) {
                player.seekTo(ms);
                seekPending = !player.isPlaying();
            }
        } catch (Exception ignored) { }
    }

    public boolean isPlaying() {
        if (!prepared) return false;
        try { return player != null && player.isPlaying(); } catch (Exception e) { return false; }
    }

    /** Плеер должен играть (играет или готовится к запуску), а не стоять на паузе. */
    public boolean isPlayRequested() { return playWhenReady; }

    public int getPosition() {
        if (prepared) {
            try {
                if (player != null) {
                    // Пока идёт seek на паузе, не показываем промежуточную позицию ключевого кадра.
                    if (seekPending && !player.isPlaying()) return Math.max(0, pendingSeek);
                    int pos = player.getCurrentPosition();
                    if (pos >= 0) return pos;
                }
            } catch (Exception ignored) { }
        }
        return Math.max(0, pendingSeek);
    }

    public void setSpeed(float speed) {
        if (!prepared) return;
        try {
            if (player != null) {
                PlaybackParams params = player.getPlaybackParams();
                params.setSpeed(speed);
                player.setPlaybackParams(params);
            }
        } catch (Exception ignored) { }
    }

    public int getDuration() {
        if (!prepared) return 0;
        try {
            if (player != null) return player.getDuration();
        } catch (Exception ignored) { }
        return 0;
    }

    public void release() {
        releasePlayer();
        abandonFocus();
    }

    /** Полностью забыть выбранное видео, чтобы повторно созданная поверхность его не открыла. */
    public void clear() {
        pendingUri = null;
        pendingSeek = 0;
        playWhenReady = false;
        releasePlayer();
        abandonFocus();
    }

    private void releasePlayer() {
        try {
            if (player != null) {
                player.reset();
                player.release();
            }
        } catch (Exception ignored) { }
        player = null;
        prepared = false;
        seekPending = false;
        ducked = false;
        resumeOnFocusGain = false;
        try {
            if (surface != null) surface.release();
        } catch (Exception ignored) { }
        surface = null;
    }

    /* ---------- аудиофокус ---------- */

    @SuppressWarnings("deprecation")
    private boolean requestFocus() {
        if (audioManager == null) return true;
        if (hasAudioFocus) return true;
        int result;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (focusRequest == null) {
                    AudioAttributes attrs = new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build();
                    focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                            .setAudioAttributes(attrs)
                            .setOnAudioFocusChangeListener(focusListener)
                            .build();
                }
                result = audioManager.requestAudioFocus(focusRequest);
            } else {
                result = audioManager.requestAudioFocus(focusListener,
                        AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
        } catch (Exception e) {
            result = AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        }
        hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        return hasAudioFocus;
    }

    @SuppressWarnings("deprecation")
    private void abandonFocus() {
        if (audioManager == null || !hasAudioFocus) return;
        hasAudioFocus = false;
        resumeOnFocusGain = false;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && focusRequest != null) {
                audioManager.abandonAudioFocusRequest(focusRequest);
            } else {
                audioManager.abandonAudioFocus(focusListener);
            }
        } catch (Exception ignored) { }
    }

    private void onFocusChanged(int change) {
        boolean notify = false;
        if (change == AudioManager.AUDIOFOCUS_GAIN) {
            if (ducked) {
                ducked = false;
                applyVolume(1f);
            }
            if (resumeOnFocusGain) {
                resumeOnFocusGain = false;
                try {
                    if (prepared && player != null && playWhenReady) {
                        player.start();
                        notify = true;
                    }
                } catch (Exception ignored) { }
            }
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            if (isPlaying()) {
                resumeOnFocusGain = true;
                try { player.pause(); } catch (Exception ignored) { }
                notify = true;
            }
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            if (isPlaying()) {
                ducked = true;
                applyVolume(DUCK_VOLUME);
            }
        } else if (change == AudioManager.AUDIOFOCUS_LOSS) {
            boolean wasActive = playWhenReady || isPlaying();
            resumeOnFocusGain = false;
            hasAudioFocus = false;
            playWhenReady = false;
            pauseInternal();
            notify = wasActive;
        }
        if (notify && listener != null) {
            try { listener.onPlayStateChanged(playWhenReady && isPlaying()); } catch (Exception ignored) { }
        }
    }

    private void applyVolume(float volume) {
        try { if (player != null) player.setVolume(volume, volume); } catch (Exception ignored) { }
    }

    /* ---------- пропорции + зеркало ---------- */

    private void applyTransform() {
        try {
            int vw = view.getWidth(), vh = view.getHeight();
            if (vw == 0 || vh == 0) return;
            Matrix m = new Matrix();
            if (videoW > 0 && videoH > 0) {
                float fit = Math.min((float) vw / videoW, (float) vh / videoH);
                float sx = fit / ((float) vw / videoW);
                float sy = fit / ((float) vh / videoH);
                if (mirror) sx = -sx;
                m.setScale(sx, sy, vw / 2f, vh / 2f);
            } else if (mirror) {
                m.setScale(-1f, 1f, vw / 2f, vh / 2f);
            }
            view.setTransform(m);
        } catch (Exception ignored) { }
    }

    /* ---------- SurfaceTexture ---------- */

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture st, int width, int height) {
        openIfReady();
        applyTransform();
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture st, int width, int height) {
        applyTransform();
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
        pendingSeek = getPosition();
        releasePlayer();
        abandonFocus();
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture st) { }
}
