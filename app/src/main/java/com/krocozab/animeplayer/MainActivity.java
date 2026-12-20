package com.krocozab.animeplayer;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.TextureView;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.json.JSONArray;
import org.json.JSONObject;

public class MainActivity extends Activity {

    private static final int REQ_ADD_EPISODES = 3;
    private static final int REQ_ADD_FOLDER = 4;
    private static final int SKIP_OP_MS = 85_000;   // длина типичного оппенинга аниме
    private static final int HIDE_DELAY_MS = 2_000; // экран пустой через 2 сек
    private static final int DOUBLE_TAP_MS = 320;   // окно двойного тапа
    private static final int SEEK_STEP_MS = 10_000; // перемотка двойным тапом
    private static final float EDGE_ZONE = 0.30f;   // край экрана для перемотки
    private static final String TAG = "AnimePlayer";

    private TextureView textureView;
    private MirrorPlayer player;
    private SeekBar seekBar;
    private TextView tvTitle, tvEmpty, tvLockedHint, tvTime, tvSeekHint;
    private Button btnUnlock;
    private ImageButton btnPlay;
    private LinearLayout topPanel, controlsPanel, centerControls;

    private final List<Uri> playlist = new ArrayList<>();
    private final List<String> playlistNames = new ArrayList<>();
    private final List<String> playlistFolders = new ArrayList<>();
    private final Set<String> collapsedFolders = new HashSet<>();
    /** URI, которые не удалось сделать persistable (лимит 128, чужой Intent) — не сохраняются в плейлист. */
    private final Set<String> ephemeralUris = new HashSet<>();
    private final Map<String, Integer> episodePositions = new HashMap<>();
    private final Set<String> watchedEpisodes = new HashSet<>();
    private View currentEpisodeRow;
    private int currentIndex = -1;
    private boolean locked = false;
    private boolean controlsVisible = true;
    private boolean userSeeking = false;
    private boolean ticking = false;
    private boolean resumeOnReturn = false;
    private long lastTapUp = 0;
    private float lastTapX = 0, lastTapY = 0;
    private float tapDownX = 0, tapDownY = 0;
    private SharedPreferences prefs;
    private int pendingSeekMs = 0;
    private boolean speedActive = false;
    private boolean tapCandidate = false;
    private boolean secondTap = false;
    private boolean longPressFired = false;
    private long lastSaveAt = 0;
    private BroadcastReceiver noisyReceiver;
    private long sleepTimerDeadline = 0L;
    private boolean sleepAtEpisodeEnd = false;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final Runnable hideRunnable = this::hideControls;
    private final Runnable singleTapRunnable = () -> {
        try { toggleControls(); } catch (Exception e) { log("singleTap", e); }
    };
    private final Runnable speedUpRunnable = () -> {
        try {
            if (longPressFired) return;
            longPressFired = true;
            // 2x только для реально играющего видео: setPlaybackParams с ненулевой
            // скоростью снимает паузу, поэтому на паузе удержание ничего не делает.
            if (player != null && player.isPlaying()) {
                player.setSpeed(2f);
                speedActive = true;
                try {
                    tvSeekHint.setText(R.string.speed_2x);
                    tvSeekHint.setVisibility(View.VISIBLE);
                    tvSeekHint.bringToFront();
                } catch (Exception ignored) { }
            }
        } catch (Exception e) { log("speedUp", e); }
    };
    private final Runnable seekHintRunnable = () -> {
        try { tvSeekHint.setVisibility(View.GONE); } catch (Exception ignored) { }
    };
    private final Runnable unlockHideRunnable = () -> {
        try {
            btnUnlock.setVisibility(View.GONE);
            tvLockedHint.setVisibility(View.GONE);
        } catch (Exception e) { log("unlockHide", e); }
    };
    private final Runnable sleepTimerRunnable = this::runSleepTimerTick;

    private void runSleepTimerTick() {
        try {
            if (sleepAtEpisodeEnd || sleepTimerDeadline == 0L) return;
            if (System.currentTimeMillis() >= sleepTimerDeadline) {
                sleepTimerDeadline = 0L;
                resumeOnReturn = false;
                saveSleepTimer();
                if (player != null) player.pause();
                updatePlayLabel();
                saveState();
                toast(getString(R.string.sleep_timer_finished));
            } else {
                handler.postDelayed(sleepTimerRunnable, 1000L);
            }
        } catch (Exception e) { log("sleepTimer", e); }
    }

    private final Runnable tickRunnable = new Runnable() {
        @Override
        public void run() {
            if (!ticking) return;
            updateProgress();
            long now = SystemClock.uptimeMillis();
            if (now - lastSaveAt > 5000) {
                lastSaveAt = now;
                saveState();
            }
            handler.postDelayed(this, 500);
        }
    };

    private final Runnable progressSaveRunnable = new Runnable() {
        @Override
        public void run() {
            if (isFinishing() || isDestroyed()) return;
            saveState();
            handler.postDelayed(this, 5000L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            log("UNCAUGHT on " + t.getName(), e);
            if (previous != null) previous.uncaughtException(t, e);
            else {
                Process.killProcess(Process.myPid());
                System.exit(10);
            }
        });
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);

        textureView = findViewById(R.id.videoView);
        prefs = getSharedPreferences("animeplayer", MODE_PRIVATE);
        player = new MirrorPlayer(textureView);
        player.setMirror(prefs.getBoolean("mirror", false));
        player.setListener(new MirrorPlayer.Listener() {
            @Override
            public void onPrepared(int durationMs) {
                try {
                    seekBar.setMax(Math.max(0, durationMs));
                    if (pendingSeekMs > 0) {
                        showSeekHint(getString(R.string.resume_from, fmt(pendingSeekMs)));
                        pendingSeekMs = 0;
                    }
                    updateProgress();
                    showControls();
                } catch (Exception e) { log("onPrepared", e); }
            }

            @Override
            public void onCompletion() {
                try {
                    markCurrentEpisodeWatched();
                    if (sleepAtEpisodeEnd) {
                        sleepAtEpisodeEnd = false;
                        sleepTimerDeadline = 0L;
                        saveSleepTimer();
                        player.pause();
                        updatePlayLabel();
                        saveState();
                        toast(getString(R.string.sleep_timer_finished));
                    } else {
                        nextEpisode();
                    }
                } catch (Exception e) { log("onCompletion", e); }
            }

            @Override
            public void onError() {
                try {
                    String name = (currentIndex >= 0 && currentIndex < playlistNames.size())
                            ? playlistNames.get(currentIndex) : "";
                    toast(name.isEmpty() ? "Не удалось открыть видео" : "Не удалось открыть: " + name);
                    // Битый файл не должен намертво стопорить плейлист — пробуем следующую серию.
                    if (currentIndex + 1 < playlist.size()) nextEpisode();
                } catch (Exception e) { log("onError", e); }
            }

            @Override
            public void onPlayStateChanged(boolean playing) {
                try { updatePlayLabel(); } catch (Exception e) { log("onPlayStateChanged", e); }
            }
        });
        seekBar = findViewById(R.id.seekBar);
        tvTime = findViewById(R.id.tvTime);
        tvSeekHint = findViewById(R.id.tvSeekHint);
        tvTitle = findViewById(R.id.tvTitle);
        tvEmpty = findViewById(R.id.tvEmpty);
        tvLockedHint = findViewById(R.id.tvLockedHint);
        btnUnlock = findViewById(R.id.btnUnlock);
        btnPlay = findViewById(R.id.btnPlay);
        topPanel = findViewById(R.id.topPanel);
        controlsPanel = findViewById(R.id.controlsPanel);
        centerControls = findViewById(R.id.centerControls);

        ImageButton btnMenu = findViewById(R.id.btnMenu);
        Button btnPrev = findViewById(R.id.btnPrev);
        Button btnNext = findViewById(R.id.btnNext);
        Button btnSkipOp = findViewById(R.id.btnSkipOp);
        Button btnLock = findViewById(R.id.btnLock);

        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (!fromUser) return;
                try { tvTime.setText(getString(R.string.time_format, fmt(progress), fmt(player.getDuration()))); }
                catch (Exception e) { log("seekLabel", e); }
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
                userSeeking = true;
                bump();
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                userSeeking = false;
                try { player.seekTo(sb.getProgress()); } catch (Exception e) { log("seek", e); }
                saveState();
                bump();
            }
        });

        btnMenu.setOnClickListener(v -> showOverflowMenu(v));
        btnPrev.setOnClickListener(v -> { try { prevEpisode(); } catch (Exception e) { log("prev", e); } bump(); });
        btnNext.setOnClickListener(v -> { try { nextEpisode(); } catch (Exception e) { log("next", e); } bump(); });
        btnSkipOp.setOnClickListener(v -> { try { skipOpening(); } catch (Exception e) { log("skipOp", e); } bump(); });
        btnPlay.setOnClickListener(v -> {
            try {
                if (player.isPlaying()) player.pause();
                else player.start();
            } catch (Exception e) { log("playToggle", e); }
            updatePlayLabel();
            saveState();
            bump();
        });
        btnLock.setOnClickListener(v -> setLocked(true));
        btnUnlock.setOnClickListener(v -> setLocked(false));

        registerNoisyReceiver();
        boolean openedFromIntent = false;
        try { openedFromIntent = handleIntent(getIntent()); } catch (Exception e) { log("handleIntent", e); }
        if (!openedFromIntent) {
            try { restoreState(); } catch (Exception e) { log("restoreState", e); }
        }
        if (savedInstanceState != null && savedInstanceState.getBoolean("locked", false)) {
            setLocked(true);
        }
        restoreSleepTimer();
        handler.postDelayed(progressSaveRunnable, 5000L);
        updateButtons();
        updateProgress();
        startTicker();
        scheduleHide();
    }

    /** Пауза при отключении наушников/Bluetooth-гарнитуры, чтобы звук не шёл из динамика. */
    private void registerNoisyReceiver() {
        try {
            noisyReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null || !AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) return;
                    try {
                        if (player != null) player.pause();
                    } catch (Exception e) { log("noisy", e); }
                    updatePlayLabel();
                    saveState();
                }
            };
            IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(noisyReceiver, filter);
            }
        } catch (Exception e) { log("registerNoisyReceiver", e); }
    }

    /* ---------- автоскрытие контролов через 2 сек ---------- */

    private void scheduleHide() {
        try {
            handler.removeCallbacks(hideRunnable);
            handler.postDelayed(hideRunnable, HIDE_DELAY_MS);
        } catch (Exception e) { log("scheduleHide", e); }
    }

    private void bump() { try { showControls(); } catch (Exception e) { log("bump", e); } }

    private void showControls() {
        if (locked) return;
        controlsVisible = true;
        topPanel.setVisibility(View.VISIBLE);
        controlsPanel.setVisibility(View.VISIBLE);
        if (centerControls != null) centerControls.setVisibility(playlist.isEmpty() ? View.GONE : View.VISIBLE);
        updateProgress();
        startTicker();
        scheduleHide();
    }

    private void hideControls() {
        if (locked) return;
        if (userSeeking) { scheduleHide(); return; }
        controlsVisible = false;
        topPanel.setVisibility(View.GONE);
        controlsPanel.setVisibility(View.GONE);
        if (centerControls != null) centerControls.setVisibility(View.GONE);
        stopTicker();
    }

    private void startTicker() {
        if (ticking) return;
        ticking = true;
        handler.post(tickRunnable);
    }

    private void stopTicker() {
        ticking = false;
        handler.removeCallbacks(tickRunnable);
    }

    private void updateProgress() {
        try {
            int dur = player.getDuration();
            int pos = player.getPosition();
            if (dur > 0) {
                if (seekBar.getMax() != dur) seekBar.setMax(dur);
                if (!userSeeking) seekBar.setProgress(Math.max(0, Math.min(pos, dur)));
            }
            tvTime.setText(getString(R.string.time_format, fmt(pos), fmt(dur)));
        } catch (Exception e) {
            /* плеер может быть ещё не готов */
        }
        updatePlayLabel();
    }

    private void updatePlayLabel() {
        try {
            if (btnPlay == null) return;
            boolean playing = player.isPlaying();
            btnPlay.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
            btnPlay.setContentDescription(getString(playing ? R.string.pause : R.string.play));
        } catch (Exception e) { /* ignore */ }
    }

    private String fmt(int ms) {
        return FormatUtils.fmtTime(ms);
    }

    private void toggleControls() { if (controlsVisible) hideControls(); else showControls(); }

    /* ---------- меню выбора серии ---------- */

    private void showEpisodeMenu() {
        try {
            if (playlist.isEmpty()) { toast(getString(R.string.no_episodes)); return; }
            handler.removeCallbacks(hideRunnable);

            final Dialog dialog = new Dialog(this);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            dialog.setContentView(R.layout.episodes_dialog);

            Window w = dialog.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
                w.setDimAmount(0.5f);
                w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND
                        | WindowManager.LayoutParams.FLAG_FULLSCREEN);
                w.setGravity(Gravity.BOTTOM);
            }

            View root = dialog.findViewById(R.id.epRoot);
            View card = dialog.findViewById(R.id.epCard);
            LinearLayout list = dialog.findViewById(R.id.epList);
            ScrollView scroll = dialog.findViewById(R.id.epScroll);
            TextView count = dialog.findViewById(R.id.tvEpCount);
            View close = dialog.findViewById(R.id.btnEpClose);

            if (root != null) root.setOnClickListener(v -> dialog.dismiss());
            if (card != null) card.setOnClickListener(v -> { });
            if (close != null) close.setOnClickListener(v -> dialog.dismiss());
            if (count != null) count.setText(FormatUtils.countLabel(playlist.size()));

            buildEpisodeList(list, dialog);

            dialog.setOnDismissListener(d -> scheduleHide());
            dialog.show();

            if (card != null) {
                card.setAlpha(0f);
                card.setTranslationY(dp(26));
                card.post(() -> {
                    try { card.animate().alpha(1f).translationY(0f).setDuration(180).start(); }
                    catch (Exception ignored) { }
                });
            }

            if (scroll != null) {
                scroll.post(() -> {
                    try {
                        int maxH = (int) (getResources().getDisplayMetrics().heightPixels * 0.62f);
                        if (list != null && list.getHeight() > maxH) {
                            android.view.ViewGroup.LayoutParams lp = scroll.getLayoutParams();
                            lp.height = maxH;
                            scroll.setLayoutParams(lp);
                        }
                        final View row = currentEpisodeRow;
                        if (row != null) {
                            row.post(() -> {
                                try {
                                    android.graphics.Rect r = new android.graphics.Rect(0, 0, row.getWidth(), row.getHeight());
                                    row.requestRectangleOnScreen(r, false);
                                } catch (Exception ignored) { }
                            });
                        }
                    } catch (Exception ignored) { }
                });
            }
        } catch (Exception e) {
            log("showEpisodeMenu", e);
            toast("Не удалось открыть список серий");
            scheduleHide();
        }
    }

    private void buildEpisodeList(LinearLayout list, Dialog dialog) {
        if (list == null) return;
        list.removeAllViews();
        currentEpisodeRow = null;

        int n = Math.min(playlist.size(), playlistNames.size());
        Map<String, List<Integer>> groups = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            String folder = folderAt(i);
            List<Integer> bucket = groups.get(folder);
            if (bucket == null) {
                bucket = new ArrayList<>();
                groups.put(folder, bucket);
            }
            bucket.add(i);
        }

        for (Map.Entry<String, List<Integer>> entry : groups.entrySet()) {
            String folder = entry.getKey();
            List<Integer> indices = entry.getValue();
            boolean hasCurrent = indices.contains(currentIndex);
            boolean collapsed = collapsedFolders.contains(folder) && !hasCurrent;

            LinearLayout container = new LinearLayout(this);
            container.setOrientation(LinearLayout.VERTICAL);
            container.setVisibility(collapsed ? View.GONE : View.VISIBLE);

            View header = makeFolderHeader(folder, indices.size(), container);
            list.addView(header, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));
            list.addView(container, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

            for (int idx : indices) container.addView(makeEpisodeRow(idx, dialog));
        }
    }

    private View makeFolderHeader(final String folder, int count, final LinearLayout container) {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundResource(R.drawable.bg_sheet_item);
        header.setClickable(true);
        header.setFocusable(true);
        header.setPadding(dp(8), 0, dp(8), 0);

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_folder);
        icon.setAlpha(0.75f);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(18), dp(18));
        ilp.rightMargin = dp(9);
        header.addView(icon, ilp);

        TextView name = new TextView(this);
        name.setText(folder);
        name.setTextColor(0xE6FFFFFF);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        name.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setIncludeFontPadding(false);
        header.addView(name, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView cnt = new TextView(this);
        cnt.setText(String.valueOf(count));
        cnt.setTextColor(0x59FFFFFF);
        cnt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        cnt.setIncludeFontPadding(false);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.leftMargin = dp(8);
        clp.rightMargin = dp(6);
        header.addView(cnt, clp);

        final ImageView arrow = new ImageView(this);
        arrow.setImageResource(R.drawable.ic_chevron);
        arrow.setAlpha(0.6f);
        arrow.setRotation(container.getVisibility() == View.VISIBLE ? 0f : -90f);
        header.addView(arrow, new LinearLayout.LayoutParams(dp(16), dp(16)));

        header.setOnClickListener(v -> {
            boolean collapse = container.getVisibility() == View.VISIBLE;
            container.setVisibility(collapse ? View.GONE : View.VISIBLE);
            arrow.animate().rotation(collapse ? -90f : 0f).setDuration(140).start();
            if (collapse) collapsedFolders.add(folder);
            else collapsedFolders.remove(folder);
            bump();
        });
        return header;
    }

    private View makeEpisodeRow(final int index, final Dialog dialog) {
        final boolean current = index == currentIndex;

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundResource(current ? R.drawable.bg_sheet_current : R.drawable.bg_sheet_item);
        row.setClickable(true);
        row.setFocusable(true);
        row.setMinimumHeight(dp(48));
        row.setPadding(dp(14), dp(4), dp(10), dp(4));

        TextView num = new TextView(this);
        num.setText(String.valueOf(index + 1));
        num.setGravity(Gravity.CENTER);
        num.setBackgroundResource(current ? R.drawable.bg_number_current : R.drawable.bg_number);
        num.setTextColor(current ? 0xFF141418 : 0x99FFFFFF);
        num.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        num.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        num.setIncludeFontPadding(false);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(dp(30), dp(20));
        nlp.rightMargin = dp(10);
        row.addView(num, nlp);

        TextView name = new TextView(this);
        name.setText(FormatUtils.episodeTitle(playlistNames.get(index), getString(R.string.episode)));
        name.setTextColor(current ? 0xFFFFFFFF : 0xD9FFFFFF);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        if (current) {
            name.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        }
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        name.setIncludeFontPadding(false);
        row.addView(name, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        String episodeUri = playlist.get(index) == null ? "" : playlist.get(index).toString();
        TextView status = new TextView(this);
        status.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        status.setIncludeFontPadding(false);
        if (watchedEpisodes.contains(episodeUri)) {
            status.setText(R.string.watched_mark);
            status.setTextColor(0xFF8BD5A6);
        } else {
            int resumeAt = episodePositions.containsKey(episodeUri) ? episodePositions.get(episodeUri) : 0;
            if (index == currentIndex && player != null) resumeAt = player.getPosition();
            if (resumeAt > 10_000) {
                status.setText(getString(R.string.progress_at, fmt(resumeAt)));
                status.setTextColor(0x99FFFFFF);
            }
        }
        if (!TextUtils.isEmpty(status.getText())) {
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            slp.leftMargin = dp(8);
            row.addView(status, slp);
        }

        if (current) {
            ImageView play = new ImageView(this);
            play.setImageResource(R.drawable.ic_small_play);
            play.setColorFilter(0xFFFF5C8A);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(dp(13), dp(13));
            plp.leftMargin = dp(8);
            row.addView(play, plp);
            currentEpisodeRow = row;
        }

        row.setOnClickListener(v -> {
            try { dialog.dismiss(); } catch (Exception ignored) { }
            try {
                if (index != currentIndex) playAt(index, 0);
            } catch (Exception e) { log("menu select", e); toast("Ошибка перехода к серии"); }
            bump();
        });
        row.setOnLongClickListener(v -> {
            dialog.dismiss();
            showPlaylistActions(index);
            return true;
        });
        return row;
    }

    private void showPlaylistActions(int index) {
        if (index < 0 || index >= playlist.size()) return;
        String name = index < playlistNames.size() ? FormatUtils.episodeTitle(
                playlistNames.get(index), getString(R.string.episode)) : getString(R.string.episode);
        String[] actions = playlist.size() > 1
                ? new String[]{getString(R.string.remove_episode), getString(R.string.clear_playlist)}
                : new String[]{getString(R.string.clear_playlist)};
        new AlertDialog.Builder(this)
                .setTitle(name)
                .setItems(actions, (dialog, which) -> {
                    if (playlist.size() > 1 && which == 0) removeEpisode(index);
                    else clearPlaylist();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private Uri currentUri() {
        return currentIndex >= 0 && currentIndex < playlist.size() ? playlist.get(currentIndex) : null;
    }

    private void rememberCurrentPosition() {
        Uri uri = currentUri();
        if (uri == null || watchedEpisodes.contains(uri.toString())
                || ephemeralUris.contains(uri.toString()) || player == null) return;
        episodePositions.put(uri.toString(), Math.max(0, player.getPosition()));
    }

    private void markCurrentEpisodeWatched() {
        Uri uri = currentUri();
        if (uri == null) return;
        String key = uri.toString();
        watchedEpisodes.add(key);
        episodePositions.remove(key);
        saveState();
    }

    private void removeEpisode(int index) {
        if (index < 0 || index >= playlist.size()) return;
        rememberCurrentPosition();
        boolean removingCurrent = index == currentIndex;
        boolean resumePlayback = player != null && player.isPlayRequested();
        String removedUri = playlist.get(index) == null ? "" : playlist.get(index).toString();
        Uri playingUri = currentUri();
        playlist.remove(index);
        if (index < playlistNames.size()) playlistNames.remove(index);
        if (index < playlistFolders.size()) playlistFolders.remove(index);
        episodePositions.remove(removedUri);
        watchedEpisodes.remove(removedUri);
        if (removingCurrent) {
            int nextIndex = Math.min(index, playlist.size() - 1);
            if (player != null) player.release();
            currentIndex = -1;
            if (nextIndex >= 0) {
                playAt(nextIndex, 0, resumePlayback);
            } else {
                clearPlaybackUi();
            }
        } else {
            if (index < currentIndex) currentIndex--;
            if (playingUri != null) {
                for (int i = 0; i < playlist.size(); i++) {
                    if (playingUri.equals(playlist.get(i).toString())) currentIndex = i;
                }
            }
            updateCurrentTitle();
            updateButtons();
        }
        saveState();
        showEpisodeMenu();
    }

    private void clearPlaylist() {
        handler.removeCallbacks(hideRunnable);
        cancelSleepTimer(false);
        playlist.clear();
        playlistNames.clear();
        playlistFolders.clear();
        episodePositions.clear();
        watchedEpisodes.clear();
        currentIndex = -1;
        if (player != null) {
            player.clear();
        }
        clearPlaybackUi();
        saveState();
    }

    private void clearPlaybackUi() {
        if (player != null) {
            player.clear();
        }
        currentIndex = -1;
        tvTitle.setText("");
        tvEmpty.setVisibility(View.VISIBLE);
        seekBar.setProgress(0);
        seekBar.setMax(0);
        tvTime.setText(R.string.time_zero);
        updateButtons();
        updatePlayLabel();
    }

    private void updateCurrentTitle() {
        if (currentIndex >= 0 && currentIndex < playlist.size() && tvTitle != null) {
            tvTitle.setText(labelOf(currentIndex));
        }
    }

    private String folderAt(int index) {
        if (index < 0 || index >= playlist.size()) return getString(R.string.folder_other);
        while (playlistFolders.size() <= index) playlistFolders.add("");
        String folder = playlistFolders.get(index);
        if (folder == null || folder.trim().isEmpty()) {
            folder = folderOf(playlist.get(index));
            playlistFolders.set(index, folder);
        }
        return folder;
    }

    private String folderOf(Uri uri) {
        try {
            if (uri == null) return getString(R.string.folder_other);
            if ("file".equals(uri.getScheme())) {
                String path = uri.getPath();
                if (path != null) {
                    int slash = path.lastIndexOf('/');
                    if (slash > 0) return path.substring(0, slash);
                }
            }
            if (DocumentsContract.isDocumentUri(this, uri)) {
                String authority = uri.getAuthority();
                if (authority != null) {
                    if (authority.endsWith("downloads.documents")) return "Загрузки";
                    if (authority.endsWith("media.documents")) return "Галерея";
                }
                String id = DocumentsContract.getDocumentId(uri);
                if (id != null) {
                    int colon = id.indexOf(':');
                    String path = colon >= 0 ? id.substring(colon + 1) : id;
                    int slash = path.lastIndexOf('/');
                    if (slash > 0) return path.substring(0, slash);
                    if (colon >= 0) {
                        String volume = id.substring(0, colon);
                        return "primary".equalsIgnoreCase(volume) ? "Внутренняя память" : volume;
                    }
                }
            }
            String path = uri.getPath();
            if (path != null) {
                int slash = path.lastIndexOf('/');
                if (slash > 0) {
                    String dir = path.substring(0, slash);
                    int prev = dir.lastIndexOf('/');
                    return prev >= 0 ? dir.substring(prev + 1) : dir;
                }
            }
        } catch (Exception ignored) { }
        return getString(R.string.folder_other);
    }

    /* ---------- остальное ---------- */

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        try { handleIntent(intent); } catch (Exception e) { log("onNewIntent", e); }
    }

    /** @return true, если Intent содержал видео и плейлист был заменён. */
    private boolean handleIntent(Intent intent) {
        if (intent == null) return false;
        String action = intent.getAction();
        Uri uri = null;
        if (Intent.ACTION_VIEW.equals(action)) {
            uri = intent.getData();
        } else if (Intent.ACTION_SEND.equals(action)) {
            uri = streamExtra(intent);
            if (uri == null && intent.getClipData() != null && intent.getClipData().getItemCount() > 0) {
                uri = intent.getClipData().getItemAt(0).getUri();
            }
        }
        if (uri == null) return false;
        rememberCurrentPosition();
        takePermission(uri);
        final List<Uri> single = new ArrayList<>();
        single.add(uri);
        final List<String> names = new ArrayList<>();
        names.add(getString(R.string.video_fallback));
        final List<String> folders = new ArrayList<>();
        folders.add(getString(R.string.folder_other));
        replacePlaylist(single, names, folders);
        playAt(0, 0);
        // Имя файла и папку узнаём в фоне, чтобы не тормозить UI запросом к провайдеру.
        final String expected = uri.toString();
        loadEntriesAsync(single, (loadedNames, loadedFolders) -> {
            if (playlist.size() == 1 && playlist.get(0) != null
                    && expected.equals(playlist.get(0).toString())) {
                playlistNames.clear();
                playlistNames.addAll(loadedNames);
                playlistFolders.clear();
                playlistFolders.addAll(loadedFolders);
                if (currentIndex == 0 && tvTitle != null) tvTitle.setText(labelOf(0));
                saveState();
            }
        });
        return true;
    }

    @SuppressWarnings("deprecation")
    private Uri streamExtra(Intent intent) {
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
        }
        return intent.getParcelableExtra(Intent.EXTRA_STREAM);
    }

    /* ---------- меню «⋮» ---------- */

    private void showOverflowMenu(View anchor) {
        try {
            final Dialog dialog = new Dialog(this);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            dialog.setContentView(R.layout.menu_dialog);

            Window w = dialog.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
                w.setDimAmount(0.35f);
                w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND
                        | WindowManager.LayoutParams.FLAG_FULLSCREEN);
                w.setGravity(Gravity.TOP | Gravity.END);
            }

            View root = dialog.findViewById(R.id.menuRoot);
            View card = dialog.findViewById(R.id.menuCard);
            ImageView check = dialog.findViewById(R.id.ivMirrorCheck);

            if (check != null) {
                check.setVisibility(player != null && player.isMirror() ? View.VISIBLE : View.GONE);
            }
            TextView sleepLabel = dialog.findViewById(R.id.tvSleepTimerLabel);
            if (sleepLabel != null) {
                long now = System.currentTimeMillis();
                if (sleepTimerDeadline > now) {
                    long minutes = Math.max(1L, (sleepTimerDeadline - now + 59_999L) / 60_000L);
                    sleepLabel.setText(getString(R.string.sleep_timer_active,
                            getString(R.string.sleep_minutes_short, (int) minutes)));
                } else if (sleepAtEpisodeEnd) {
                    sleepLabel.setText(getString(R.string.sleep_timer_active, getString(R.string.sleep_end_short)));
                }
            }
            if (root != null) root.setOnClickListener(v -> dialog.dismiss());
            if (card != null) {
                card.setOnClickListener(v -> { /* поглощаем клик */ });
                card.setAlpha(0f);
                card.setScaleX(0.92f);
                card.setScaleY(0.92f);
                card.setPivotX(card.getWidth());
                card.post(() -> {
                    try {
                        card.setPivotX(card.getWidth());
                        card.setPivotY(0f);
                        card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(150).start();
                    } catch (Exception ignored) { }
                });
            }

            bindRow(dialog, R.id.rowList, this::showEpisodeMenu);
            bindRow(dialog, R.id.rowAddEpisodes, this::pickAddEpisodes);
            bindRow(dialog, R.id.rowAddFolder, this::pickFolder);
            bindRow(dialog, R.id.rowSleepTimer, this::showSleepTimerDialog);
            bindRow(dialog, R.id.rowMirror, () -> {
                boolean on = !(player != null && player.isMirror());
                if (player != null) player.setMirror(on);
                if (prefs != null) prefs.edit().putBoolean("mirror", on).apply();
                if (check != null) check.setVisibility(on ? View.VISIBLE : View.GONE);
                showSeekHint(getString(on ? R.string.mirror_on : R.string.mirror_off));
            });

            dialog.show();
        } catch (Exception e) { log("overflow", e); }
    }

    private void bindRow(Dialog dialog, int id, Runnable action) {
        View row = dialog.findViewById(id);
        if (row == null) return;
        row.setOnClickListener(v -> {
            try {
                action.run();
                bump();
            } catch (Exception e) { log("menuRow", e); }
            dialog.dismiss();
        });
    }

    /* ---------- сохранение и восстановление плейлиста ---------- */

    private void saveState() {
        try {
            if (prefs == null) return;
            Uri currentUri = currentUri();
            int pos = Math.max(0, player == null ? 0 : player.getPosition());
            int duration = player == null ? 0 : player.getDuration();
            if (currentUri != null && !ephemeralUris.contains(currentUri.toString())) {
                String key = currentUri.toString();
                if (duration > 0 && pos >= duration * 0.9f) {
                    watchedEpisodes.add(key);
                    episodePositions.remove(key);
                } else if (!watchedEpisodes.contains(key)) {
                    episodePositions.put(key, pos);
                }
            }
            JSONArray arr = new JSONArray();
            for (int i = 0; i < playlist.size(); i++) {
                Uri u = playlist.get(i);
                if (u == null) continue;
                // Непереносимые (не persistable) URI после перезапуска не откроются — не сохраняем их.
                if (ephemeralUris.contains(u.toString())) continue;
                JSONObject o = new JSONObject();
                o.put("uri", u.toString());
                o.put("name", i < playlistNames.size() ? playlistNames.get(i) : "");
                o.put("folder", folderAt(i));
                arr.put(o);
            }
            boolean autoplay = player != null && player.isPlayRequested();
            JSONObject positions = new JSONObject();
            for (Map.Entry<String, Integer> entry : episodePositions.entrySet()) {
                positions.put(entry.getKey(), entry.getValue());
            }
            JSONArray watched = new JSONArray();
            for (String uri : watchedEpisodes) watched.put(uri);
            prefs.edit()
                    .putString("playlist", arr.toString())
                    .putInt("index", Math.max(0, currentIndex))
                    .putString("currentUri", currentUri == null ? "" : currentUri.toString())
                    .putInt("position", pos)
                    .putString("episodePositions", positions.toString())
                    .putString("watchedEpisodes", watched.toString())
                    .putBoolean("autoplay", autoplay)
                    .apply();
        } catch (Exception e) { log("saveState", e); }
    }

    private void restoreState() throws Exception {
        if (prefs == null) return;
        String raw = prefs.getString("playlist", "");
        if (raw == null || raw.isEmpty()) { updateButtons(); return; }
        JSONArray arr = new JSONArray(raw);
        episodePositions.clear();
        watchedEpisodes.clear();
        JSONObject storedPositions = new JSONObject(prefs.getString("episodePositions", "{}"));
        java.util.Iterator<String> positionKeys = storedPositions.keys();
        while (positionKeys.hasNext()) {
            String uri = positionKeys.next();
            episodePositions.put(uri, Math.max(0, storedPositions.optInt(uri, 0)));
        }
        JSONArray storedWatched = new JSONArray(prefs.getString("watchedEpisodes", "[]"));
        for (int i = 0; i < storedWatched.length(); i++) {
            String uri = storedWatched.optString(i, "");
            if (!uri.isEmpty()) watchedEpisodes.add(uri);
        }
        List<Uri> uris = new ArrayList<>();
        List<String> names = new ArrayList<>();
        List<String> folders = new ArrayList<>();
        String currentUri = prefs.getString("currentUri", "");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String u = o.optString("uri", "");
            if (u.isEmpty()) continue;
            Uri uri = Uri.parse(u);
            // Файл удалили или доступ к URI отозвали — тихо выкидываем запись.
            if (!isStoredUriAccessible(uri)) continue;
            uris.add(uri);
            String name = o.optString("name", getString(R.string.video_fallback));
            names.add(name == null || name.isEmpty() ? getString(R.string.video_fallback) : name);
            String folder = o.optString("folder", "");
            folders.add(folder == null || folder.isEmpty() ? folderOf(uri) : folder);
        }
        if (uris.isEmpty()) {
            prefs.edit().remove("playlist").remove("currentUri").apply();
            updateButtons();
            return;
        }
        sortEntries(uris, names, folders);
        int idx = -1;
        if (!currentUri.isEmpty()) {
            for (int i = 0; i < uris.size(); i++) {
                if (currentUri.equals(uris.get(i).toString())) {
                    idx = i;
                    break;
                }
            }
        }
        playlist.clear();
        playlist.addAll(uris);
        playlistNames.clear();
        playlistNames.addAll(names);
        playlistFolders.clear();
        playlistFolders.addAll(folders);
        if (idx < 0) {
            idx = prefs.getInt("index", 0);
            if (idx < 0 || idx >= playlist.size()) idx = 0;
        }
        currentIndex = idx;
        String selectedUri = playlist.get(idx).toString();
        pendingSeekMs = watchedEpisodes.contains(selectedUri)
                ? 0 : Math.max(0, episodePositions.containsKey(selectedUri)
                        ? episodePositions.get(selectedUri) : prefs.getInt("position", 0));
        boolean autoplay = prefs.getBoolean("autoplay", true);
        try {
            player.open(playlist.get(idx), pendingSeekMs, autoplay);
            tvEmpty.setVisibility(View.GONE);
            tvTitle.setText(labelOf(idx));
            updateButtons();
            updatePlayLabel();
        } catch (Exception e) { log("restorePlay", e); }
    }

    private boolean isStoredUriAccessible(Uri uri) {
        try {
            if (uri == null) return false;
            String scheme = uri.getScheme();
            if ("file".equals(scheme)) {
                String path = uri.getPath();
                return path != null && new java.io.File(path).exists();
            }
            if ("content".equals(scheme)) {
                for (android.content.UriPermission perm : getContentResolver().getPersistedUriPermissions()) {
                    if (perm.isReadPermission() && grantsUri(perm.getUri(), uri)) return true;
                }
            }
        } catch (Exception e) { log("isStoredUriAccessible", e); }
        return false;
    }

    private String labelOf(int index) {
        String fallback = getString(R.string.video_fallback);
        String label = (index >= 0 && index < playlistNames.size()) ? playlistNames.get(index) : fallback;
        if (label == null || label.isEmpty()) label = fallback;
        if (playlist.size() > 1) label = (index + 1) + "/" + playlist.size() + " · " + label;
        return label;
    }

    private void pickAddEpisodes() {
        launchPicker();
    }

    private void showSleepTimerDialog() {
        String[] choices = {
                getString(R.string.sleep_off),
                getString(R.string.sleep_15),
                getString(R.string.sleep_30),
                getString(R.string.sleep_45),
                getString(R.string.sleep_60),
                getString(R.string.sleep_end_episode)
        };
        new AlertDialog.Builder(this)
                .setTitle(R.string.sleep_timer)
                .setItems(choices, (dialog, which) -> {
                    if (which == 0) {
                        cancelSleepTimer(true);
                    } else if (which == choices.length - 1) {
                        if (playlist.isEmpty()) {
                            toast(getString(R.string.no_episodes));
                        } else {
                            handler.removeCallbacks(sleepTimerRunnable);
                            sleepTimerDeadline = 0L;
                            sleepAtEpisodeEnd = true;
                            saveSleepTimer();
                            toast(getString(R.string.sleep_set_end_episode));
                        }
                    } else {
                        setSleepTimer(which * 15);
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void setSleepTimer(int minutes) {
        handler.removeCallbacks(sleepTimerRunnable);
        sleepAtEpisodeEnd = false;
        sleepTimerDeadline = System.currentTimeMillis() + minutes * 60_000L;
        saveSleepTimer();
        handler.postDelayed(sleepTimerRunnable, 1000L);
        toast(getString(R.string.sleep_set_minutes, minutes));
    }

    private void cancelSleepTimer(boolean notify) {
        handler.removeCallbacks(sleepTimerRunnable);
        boolean active = sleepTimerDeadline != 0L || sleepAtEpisodeEnd;
        sleepTimerDeadline = 0L;
        sleepAtEpisodeEnd = false;
        saveSleepTimer();
        if (notify && active) toast(getString(R.string.sleep_cancelled));
    }

    private void saveSleepTimer() {
        if (prefs == null) return;
        prefs.edit()
                .putLong("sleepTimerDeadline", sleepTimerDeadline)
                .putBoolean("sleepAtEpisodeEnd", sleepAtEpisodeEnd)
                .apply();
    }

    private void restoreSleepTimer() {
        if (prefs == null) return;
        sleepTimerDeadline = prefs.getLong("sleepTimerDeadline", 0L);
        sleepAtEpisodeEnd = prefs.getBoolean("sleepAtEpisodeEnd", false);
        if (sleepAtEpisodeEnd && playlist.isEmpty()) {
            sleepAtEpisodeEnd = false;
            saveSleepTimer();
        }
        if (sleepTimerDeadline > 0L) {
            if (sleepTimerDeadline <= System.currentTimeMillis()) {
                sleepTimerRunnable.run();
            } else {
                handler.postDelayed(sleepTimerRunnable, 1000L);
            }
        }
    }

    private void pickFolder() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQ_ADD_FOLDER);
        } catch (Exception e) {
            log("pickFolder", e);
            toast(getString(R.string.no_picker));
        }
    }

    private void launchPicker() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("video/*");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(i, REQ_ADD_EPISODES);
        } catch (Exception e) {
            // GET_CONTENT не даёт persistable-разрешений, поэтому после него плейлист не сохранить.
            log("launchPicker", e);
            toast(getString(R.string.no_picker));
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        try {
            if (resultCode != RESULT_OK || data == null) return;

            if (requestCode == REQ_ADD_FOLDER) {
                Uri treeUri = data.getData();
                if (treeUri == null) return;
                try {
                    getContentResolver().takePersistableUriPermission(treeUri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Exception e) {
                    log("takeFolderPermission", e);
                    toast(getString(R.string.folder_access_failed));
                    return;
                }
                scanFolderAsync(treeUri);
                return;
            }
            if (requestCode != REQ_ADD_EPISODES) return;

            final List<Uri> picked = new ArrayList<>();
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    ClipData.Item item = clip.getItemAt(i);
                    Uri u = item == null ? null : item.getUri();
                    if (u != null) picked.add(u);
                }
            } else if (data.getData() != null) {
                picked.add(data.getData());
            }
            if (picked.isEmpty()) return;

            for (Uri u : picked) takePermission(u);

            // Имена и папки читаем в фоне: ContentResolver у облачных/сетевых провайдеров
            // может отвечать заметно дольше кадра.
            loadEntriesAsync(picked, (names, folders) -> {
                if (picked.size() > 1) sortEntries(picked, names, folders);
                appendPicked(picked, names, folders);
            });
        } catch (Exception e) { log("onActivityResult", e); }
    }

    private interface EntriesCallback {
        void onLoaded(List<String> names, List<String> folders);
    }

    /** Запросить имена и папки для URI в фоновом потоке, колбэк — в главном. */
    private void loadEntriesAsync(final List<Uri> uris, final EntriesCallback callback) {
        final List<Uri> copy = new ArrayList<>(uris);
        try {
            ioExecutor.execute(() -> {
                final List<String> names = new ArrayList<>(copy.size());
                final List<String> folders = new ArrayList<>(copy.size());
                for (Uri u : copy) {
                    names.add(displayName(u));
                    folders.add(folderOf(u));
                }
                handler.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    try { callback.onLoaded(names, folders); } catch (Exception e) { log("entriesCallback", e); }
                });
            });
        } catch (Exception e) { log("loadEntriesAsync", e); }
    }

    private void scanFolderAsync(Uri treeUri) {
        toast(getString(R.string.scanning_folder));
        try {
            ioExecutor.execute(() -> {
                List<Uri> uris = new ArrayList<>();
                List<String> names = new ArrayList<>();
                List<String> folders = new ArrayList<>();
                try {
                    scanFolder(treeUri, DocumentsContract.getTreeDocumentId(treeUri), uris, names, folders);
                } catch (Exception e) {
                    log("scanFolder", e);
                }
                handler.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (uris.isEmpty()) {
                        toast(getString(R.string.folder_empty));
                        return;
                    }
                    sortEntries(uris, names, folders);
                    appendPicked(uris, names, folders);
                });
            });
        } catch (Exception e) {
            log("scanFolderAsync", e);
            toast(getString(R.string.folder_access_failed));
        }
    }

    private void scanFolder(Uri treeUri, String parentId, List<Uri> uris,
                            List<String> names, List<String> folders) {
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId);
        String[] projection = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
        };
        try (Cursor cursor = getContentResolver().query(childrenUri, projection, null, null, null)) {
            if (cursor == null) return;
            int idColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID);
            int nameColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
            int mimeColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE);
            while (cursor.moveToNext()) {
                String id = cursor.getString(idColumn);
                String name = cursor.getString(nameColumn);
                String mime = cursor.getString(mimeColumn);
                if (id == null) continue;
                Uri documentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    scanFolder(treeUri, id, uris, names, folders);
                } else if ((mime != null && mime.startsWith("video/")) || FormatUtils.isVideoFileName(name)) {
                    uris.add(documentUri);
                    names.add(name == null ? getString(R.string.video_fallback) : name);
                    folders.add(nameOfDocument(parentId));
                }
            }
        } catch (Exception e) {
            log("scanFolderQuery", e);
        }
    }

    private String nameOfDocument(String documentId) {
        int slash = documentId == null ? -1 : documentId.lastIndexOf('/');
        return slash >= 0 && slash + 1 < documentId.length()
                ? documentId.substring(slash + 1) : getString(R.string.folder_other);
    }

    private void replacePlaylist(List<Uri> uris, List<String> names, List<String> folders) {
        playlist.clear();
        playlistNames.clear();
        playlistFolders.clear();
        playlist.addAll(uris);
        playlistNames.addAll(names);
        playlistFolders.addAll(folders);
        currentIndex = -1;
    }

    /**
     * Добавить серии в плейлист (с общим порядком по имени), не трогая текущую серию.
     * Если плейлист был пуст — запускает воспроизведение с первой серии.
     */
    private void appendPicked(List<Uri> add, List<String> addNames, List<String> addFolders) {
        try {
            Set<String> existing = new HashSet<>();
            for (Uri uri : playlist) if (uri != null) existing.add(uri.toString());
            List<Uri> uniqueUris = new ArrayList<>();
            List<String> uniqueNames = new ArrayList<>();
            List<String> uniqueFolders = new ArrayList<>();
            for (int i = 0; i < add.size(); i++) {
                Uri uri = add.get(i);
                if (uri == null || !existing.add(uri.toString())) continue;
                uniqueUris.add(uri);
                uniqueNames.add(i < addNames.size() ? addNames.get(i) : getString(R.string.video_fallback));
                uniqueFolders.add(i < addFolders.size() ? addFolders.get(i) : getString(R.string.folder_other));
            }
            if (uniqueUris.isEmpty()) {
                toast(getString(R.string.episodes_already_added));
                return;
            }
            boolean startPlayback = playlist.isEmpty() || currentIndex < 0 || currentIndex >= playlist.size();
            String currentUri = (!startPlayback && playlist.get(currentIndex) != null)
                    ? playlist.get(currentIndex).toString() : null;
            playlist.addAll(uniqueUris);
            playlistNames.addAll(uniqueNames);
            playlistFolders.addAll(uniqueFolders);
            sortEntries(playlist, playlistNames, playlistFolders);
            if (startPlayback) {
                playAt(0, 0);
                toast(getString(R.string.episodes_added, uniqueUris.size()));
                return;
            }
            if (currentUri != null) {
                for (int i = 0; i < playlist.size(); i++) {
                    if (playlist.get(i) != null && currentUri.equals(playlist.get(i).toString())) {
                        currentIndex = i;
                        break;
                    }
                }
            }

            // не переключаем воспроизведение на добавленные серии
            updateButtons();
            if (currentIndex >= 0 && currentIndex < playlist.size() && tvTitle != null) {
                try { tvTitle.setText(labelOf(currentIndex)); } catch (Exception ignored) { }
            }
            saveState();
            updateProgress();
            toast(getString(R.string.episodes_added, uniqueUris.size()));
        } catch (Exception e) { log("appendPicked", e); }
    }

    /** Стабильная сортировка трёх параллельных списков по имени файла. */
    private void sortEntries(List<Uri> uris, List<String> names, List<String> folders) {
        int n = Math.min(uris.size(), Math.min(names.size(), folders.size()));
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> {
            // Сначала папки, чтобы серии одной папки шли подряд (и нумерация в списке не прыгала).
            int c = FormatUtils.compareEntries(folders.get(a), names.get(a), folders.get(b), names.get(b));
            return c != 0 ? c : Integer.compare(a, b);
        });
        List<Uri> u2 = new ArrayList<>(n);
        List<String> n2 = new ArrayList<>(n);
        List<String> f2 = new ArrayList<>(n);
        for (int i : order) {
            u2.add(uris.get(i));
            n2.add(names.get(i));
            f2.add(folders.get(i));
        }
        uris.clear(); uris.addAll(u2);
        names.clear(); names.addAll(n2);
        folders.clear(); folders.addAll(f2);
    }

    /** Вернуть true, если URI удалось сделать persistable (переживёт перезапуск). */
    private boolean takePermission(Uri uri) {
        try {
            if (uri == null) return false;
            if ("content".equals(uri.getScheme())) {
                for (android.content.UriPermission permission : getContentResolver().getPersistedUriPermissions()) {
                    if (permission.isReadPermission() && grantsUri(permission.getUri(), uri)) {
                        ephemeralUris.remove(uri.toString());
                        return true;
                    }
                }
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
            ephemeralUris.remove(uri.toString());
            return true;
        } catch (Exception e) {
            ephemeralUris.add(uri.toString());
            log("takePermission", e);
            return false;
        }
    }

    private boolean grantsUri(Uri grantedUri, Uri targetUri) {
        if (grantedUri.equals(targetUri)) return true;
        try {
            if (!DocumentsContract.isTreeUri(grantedUri)
                    || grantedUri.getAuthority() == null
                    || !grantedUri.getAuthority().equals(targetUri.getAuthority())) return false;
            String rootId = DocumentsContract.getTreeDocumentId(grantedUri);
            String targetId = DocumentsContract.getDocumentId(targetUri);
            return rootId.equals(targetId) || targetId.startsWith(rootId + "/");
        } catch (Exception ignored) {
            return false;
        }
    }

    private void playAt(int index, int seekMs) {
        playAt(index, seekMs, true);
    }

    private void playAt(int index, int seekMs, boolean shouldPlay) {
        if (index < 0 || index >= playlist.size()) return;
        rememberCurrentPosition();
        String nextUri = playlist.get(index) == null ? "" : playlist.get(index).toString();
        if (watchedEpisodes.remove(nextUri)) episodePositions.remove(nextUri);
        int startAt = seekMs > 0 ? seekMs : Math.max(0, episodePositions.containsKey(nextUri)
                ? episodePositions.get(nextUri) : 0);
        currentIndex = index;
        pendingSeekMs = startAt;
        tapCandidate = false;
        secondTap = false;
        longPressFired = false;
        try {
            player.open(playlist.get(index), startAt, shouldPlay);
            speedActive = false;
            handler.removeCallbacks(speedUpRunnable);
            tvEmpty.setVisibility(View.GONE);
            tvTitle.setText(labelOf(index));
            try { seekBar.setProgress(startAt); } catch (Exception ignored) { }
            try { tvTime.setText(getString(R.string.time_format, fmt(startAt), fmt(player.getDuration()))); } catch (Exception ignored) { }
            updateButtons();
            updatePlayLabel();
            saveState();
            if (controlsVisible) startTicker();
        } catch (Exception e) { log("playAt", e); }
    }

    private void nextEpisode() {
        if (playlist.isEmpty()) return;
        if (currentIndex + 1 < playlist.size()) playAt(currentIndex + 1, 0);
        else {
            try { player.pause(); } catch (Exception ignored) { }
            updatePlayLabel();
            saveState();
        }
    }

    private void prevEpisode() {
        if (playlist.isEmpty()) return;
        if (currentIndex > 0) playAt(currentIndex - 1, 0);
        else {
            try { player.seekTo(0); player.start(); } catch (Exception ignored) { }
            saveState();
        }
    }

    private void skipOpening() {
        if (playlist.isEmpty()) return;
        try {
            int pos = player.getPosition();
            int dur = player.getDuration();
            if (dur <= 0) return;
            int target = pos + SKIP_OP_MS;
            if (dur > 0 && target > dur - 500) {
                if (playlist.size() > 1) { nextEpisode(); return; }
                target = Math.max(0, dur - 500);
            }
            player.seekTo(target);
            if (!player.isPlaying()) player.start();
            saveState();
        } catch (Exception e) { log("skipOpening", e); }
    }

    private void setLocked(boolean value) {
        try {
            locked = value;
            btnUnlock.setVisibility(locked ? View.VISIBLE : View.GONE);
            tvLockedHint.setVisibility(locked ? View.VISIBLE : View.GONE);
            if (locked) {
                /* видео НЕ ставим на паузу — блокировка только запрещает касания */
                handler.removeCallbacks(singleTapRunnable);
                handler.removeCallbacks(speedUpRunnable);
                lastTapUp = 0;
                tapCandidate = false;
                secondTap = false;
                topPanel.setVisibility(View.GONE);
                controlsPanel.setVisibility(View.GONE);
                if (centerControls != null) centerControls.setVisibility(View.GONE);
                controlsVisible = false;
                stopTicker();
                handler.removeCallbacks(hideRunnable);
                handler.removeCallbacks(unlockHideRunnable);
                handler.postDelayed(unlockHideRunnable, HIDE_DELAY_MS);
            } else {
                handler.removeCallbacks(unlockHideRunnable);
                btnUnlock.setVisibility(View.GONE);
                tvLockedHint.setVisibility(View.GONE);
                showControls();
            }
            btnUnlock.bringToFront();
        } catch (Exception e) { log("setLocked", e); }
    }

    /** Показать кнопку разблокировки на 2 секунды (и снова спрятать). */
    private void showUnlockUi() {
        try {
            btnUnlock.setVisibility(View.VISIBLE);
            tvLockedHint.setVisibility(View.VISIBLE);
            btnUnlock.bringToFront();
            handler.removeCallbacks(unlockHideRunnable);
            handler.postDelayed(unlockHideRunnable, HIDE_DELAY_MS);
        } catch (Exception e) { log("showUnlockUi", e); }
    }

    private void updateButtons() {
        boolean has = playlist.size() > 1;
        Button prev = findViewById(R.id.btnPrev);
        Button next = findViewById(R.id.btnNext);
        if (prev != null) prev.setEnabled(has);
        if (next != null) next.setEnabled(has);
        if (btnPlay != null) btnPlay.setEnabled(!playlist.isEmpty());
        // Без плейлиста центральные кнопки только перекрывают подсказку пустого состояния.
        if (centerControls != null) centerControls.setVisibility(playlist.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private String displayName(Uri uri) {
        try {
            if ("content".equals(uri.getScheme())) {
                ContentResolver cr = getContentResolver();
                Cursor c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
                if (c != null) {
                    try {
                        if (c.moveToFirst()) {
                            int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                            if (idx >= 0) {
                                String n = c.getString(idx);
                                if (n != null && !n.isEmpty()) return n;
                            }
                        }
                    } finally { c.close(); }
                }
            } else if (uri.getLastPathSegment() != null) {
                return uri.getLastPathSegment();
            }
        } catch (Exception ignored) { }
        return getString(R.string.video_fallback);
    }

    private void toast(String msg) { try { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show(); } catch (Exception ignored) { } }

    private void log(String where, Throwable e) {
        try { android.util.Log.e(TAG, where + ": " + e, e); } catch (Exception ignored) { }
    }

    /** Перемотка на deltaMs с короткой подсказкой. */
    private void seekBy(int deltaMs) {
        try {
            if (playlist.isEmpty()) return;
            int dur = player.getDuration();
            if (dur <= 0) return;
            int pos = player.getPosition();
            int target = pos + deltaMs;
            target = Math.max(0, Math.min(target, Math.max(0, dur - 300)));
            if (target == pos) return;
            player.seekTo(target);
            updateProgress();
            saveState();
            showSeekHint(deltaMs < 0 ? getString(R.string.seek_back) : getString(R.string.seek_forward));
        } catch (Exception e) { log("seekBy", e); }
    }

    private void showSeekHint(String text) {
        try {
            tvSeekHint.setText(text);
            tvSeekHint.setVisibility(View.VISIBLE);
            tvSeekHint.bringToFront();
            handler.removeCallbacks(seekHintRunnable);
            handler.postDelayed(seekHintRunnable, 1200);
        } catch (Exception e) { log("showSeekHint", e); }
    }

    /** Точка над панелями управления — там тапы обрабатывают сами кнопки. */
    private boolean isOverControls(float rawX, float rawY) {
        return inside(topPanel, rawX, rawY)
                || inside(controlsPanel, rawX, rawY)
                || inside(centerControls, rawX, rawY)
                || inside(btnUnlock, rawX, rawY);
    }

    private boolean inside(View v, float rawX, float rawY) {
        try {
            if (v == null || v.getVisibility() != View.VISIBLE) return false;
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            return rawX >= loc[0] && rawX <= loc[0] + v.getWidth()
                    && rawY >= loc[1] && rawY <= loc[1] + v.getHeight();
        } catch (Exception e) { return false; }
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (locked) {
            boolean onUnlock = false;
            if (btnUnlock.getVisibility() == View.VISIBLE) {
                int[] loc = new int[2];
                try { btnUnlock.getLocationOnScreen(loc); } catch (Exception ignored) { }
                float x = ev.getRawX(), y = ev.getRawY();
                onUnlock = x >= loc[0] && x <= loc[0] + btnUnlock.getWidth()
                        && y >= loc[1] && y <= loc[1] + btnUnlock.getHeight();
            }
            if (onUnlock) return super.dispatchTouchEvent(ev);
            /* касание по экрану в блокировке: показываем кнопку разблокировки на 2 сек */
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) showUnlockUi();
            return true;
        }

        final int action = ev.getActionMasked();
        if (secondTap) {
            // Второй тап двойного: события не отдаём вьюхам, обрабатываем сами.
            if (action == MotionEvent.ACTION_UP) {
                float x = ev.getRawX();
                int w = getWindow().getDecorView().getWidth();
                if (x < w * EDGE_ZONE) seekBy(-SEEK_STEP_MS);
                else if (x > w * (1f - EDGE_ZONE)) seekBy(SEEK_STEP_MS);
                secondTap = false;
                tapCandidate = false;
            } else if (action == MotionEvent.ACTION_CANCEL) {
                secondTap = false;
                tapCandidate = false;
            }
            return true;
        }

        if (action == MotionEvent.ACTION_DOWN) {
            handler.removeCallbacks(speedUpRunnable);
            tapCandidate = false;
            secondTap = false;
            longPressFired = false;
            float x = ev.getRawX(), y = ev.getRawY();
            if (isOverControls(x, y)) {
                // Тап по кнопке не должен превращаться в отложенный single-tap.
                handler.removeCallbacks(singleTapRunnable);
                lastTapUp = 0;
            } else {
                long now = SystemClock.uptimeMillis();
                boolean doubleTap = lastTapUp > 0
                        && now - lastTapUp <= DOUBLE_TAP_MS
                        && Math.abs(x - lastTapX) <= dp(72)
                        && Math.abs(y - lastTapY) <= dp(72);
                if (doubleTap) {
                    lastTapUp = 0;
                    handler.removeCallbacks(singleTapRunnable);
                    handler.removeCallbacks(speedUpRunnable);
                    secondTap = true;
                    tapCandidate = false;
                    return true;
                }
                tapDownX = x;
                tapDownY = y;
                tapCandidate = true;
                handler.postDelayed(speedUpRunnable, 500);
            }
        } else if (action == MotionEvent.ACTION_MOVE) {
            if (tapCandidate) {
                float x = ev.getRawX(), y = ev.getRawY();
                if (Math.abs(x - tapDownX) > dp(12) || Math.abs(y - tapDownY) > dp(12)) {
                    tapCandidate = false;
                    handler.removeCallbacks(speedUpRunnable);
                }
            }
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            handler.removeCallbacks(speedUpRunnable);
            boolean wasLong = longPressFired;
            if (speedActive) {
                try { if (player != null) player.setSpeed(1f); } catch (Exception ignored) { }
                speedActive = false;
                try { tvSeekHint.setVisibility(View.GONE); } catch (Exception ignored) { }
            }
            if (tapCandidate && !wasLong) {
                tapCandidate = false;
                if (action == MotionEvent.ACTION_UP) {
                    // Переключение панелей откладываем на окно двойного тапа:
                    // если следом придёт второй тап, singleTapRunnable будет снят.
                    lastTapUp = SystemClock.uptimeMillis();
                    lastTapX = ev.getRawX();
                    lastTapY = ev.getRawY();
                    handler.removeCallbacks(singleTapRunnable);
                    handler.postDelayed(singleTapRunnable, DOUBLE_TAP_MS);
                } else {
                    lastTapUp = 0;
                }
            } else if (wasLong) {
                tapCandidate = false;
                lastTapUp = 0;
            } else {
                scheduleHide();
            }
            tapCandidate = false;
        }
        return super.dispatchTouchEvent(ev);
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (locked) {
            // В блокировке Back не выходит из плеера, а показывает кнопку разблокировки.
            showUnlockUi();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean("locked", locked);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(speedUpRunnable);
        handler.removeCallbacks(singleTapRunnable);
        tapCandidate = false;
        secondTap = false;
        if (speedActive) {
            try { if (player != null) player.setSpeed(1f); } catch (Exception ignored) { }
            speedActive = false;
        }
        // Запоминаем, хотел ли пользователь смотреть видео, до автопаузы:
        // при возврате в приложение продолжим, а после сворачивания плеер не «залипнет».
        resumeOnReturn = player != null && player.isPlayRequested();
        saveState();
        stopTicker();
        try { if (player != null) player.pause(); } catch (Exception ignored) { }
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateProgress();
        if (controlsVisible && !locked) startTicker();
        if (resumeOnReturn) {
            resumeOnReturn = false;
            try {
                if (player != null && !playlist.isEmpty()) player.start();
            } catch (Exception e) { log("onResume", e); }
            updatePlayLabel();
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (noisyReceiver != null) {
            try { unregisterReceiver(noisyReceiver); } catch (Exception ignored) { }
            noisyReceiver = null;
        }
        stopTicker();
        try { if (player != null) player.release(); } catch (Exception ignored) { }
        try { ioExecutor.shutdownNow(); } catch (Exception ignored) { }
        super.onDestroy();
    }
}
