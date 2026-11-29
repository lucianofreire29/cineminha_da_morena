package br.com.cineminhadamorena;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

public final class MainActivity extends Activity {
    private static final int AUDIO_PERMISSION = 10;
    private static final int PROJECTION = 11;
    private static final int BG = Color.rgb(16, 13, 17);
    private static final int PANEL = Color.rgb(34, 23, 32);
    private static final int ACCENT = Color.rgb(242, 155, 142);
    private static final int TEXT = Color.rgb(255, 244, 236);
    private static final int MUTED = Color.rgb(205, 184, 196);

    private Button start;
    private Button share;
    private Button copy;
    private Button stop;
    private TextView status;
    private final Runnable update = this::render;
    private boolean requestingCapture;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        requestingCapture = state != null && state.getBoolean("requestingCapture");
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);
        LinearLayout content = column();
        content.setPadding(dp(25), dp(28), dp(25), dp(26));
        scroll.addView(content);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets safe = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                scroll.setPadding(safe.left, safe.top, safe.right, safe.bottom);
                return WindowInsets.CONSUMED;
            }
            return insets;
        });
        setContentView(scroll);
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.app_icon);
        content.addView(icon, new LinearLayout.LayoutParams(dp(55), dp(55)));
        TextView title = label("Cineminha\nda Morena", 43, TEXT);
        title.setTypeface(Typeface.create("serif", Typeface.NORMAL));
        add(content, title, 13);
        add(content, label("Compartilhe a tela do seu Android e assistam juntos.", 17, MUTED), 9);

        LinearLayout panel = column();
        panel.setPadding(dp(17), dp(18), dp(17), dp(19));
        panel.setBackground(rounded(PANEL, 18));
        add(content, panel, 24);

        TextView heading = label("Sua transmissão", 24, TEXT);
        heading.setTypeface(Typeface.create("serif", Typeface.NORMAL));
        add(panel, heading, 0);
        status = label("", 15, MUTED);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(panel, status, 7);

        start = button("Iniciar transmissão", true);
        start.setOnClickListener(view -> requestCapture());
        add(panel, start, 15);

        share = button("Compartilhar convite", true);
        share.setOnClickListener(view -> shareInvite());
        add(panel, share, 15);

        copy = button("Copiar convite", false);
        copy.setOnClickListener(view -> copyInvite());
        add(panel, copy, 8);

        stop = button("Encerrar transmissão", false);
        stop.setOnClickListener(view -> {
            stopService(new Intent(this, CaptureService.class));
            stop.setEnabled(false);
        });
        add(panel, stop, 8);

        TextView tip = label("Quando sua convidada abrir o link, você pode ir para o app do filme. O som é compartilhado quando o app de origem permite.", 15, MUTED);
        add(content, tip, 19);
        render();
    }

    @Override
    protected void onStart() {
        super.onStart();
        CaptureService.listener = update;
        render();
    }

    @Override
    protected void onStop() {
        if (CaptureService.listener == update) CaptureService.listener = null;
        super.onStop();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("requestingCapture", requestingCapture);
        super.onSaveInstanceState(state);
    }

    private void requestCapture() {
        if (requestingCapture || CaptureService.state.active()) return;
        requestingCapture = true;
        render();
        boolean needsAudio = checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED;
        boolean needsNotifications = Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED;
        if (needsAudio && needsNotifications) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS},
                    AUDIO_PERMISSION);
        } else if (needsAudio) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, AUDIO_PERMISSION);
        } else if (needsNotifications) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, AUDIO_PERMISSION);
        } else {
            showProjectionPrompt();
        }
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == AUDIO_PERMISSION) showProjectionPrompt();
    }

    private void showProjectionPrompt() {
        MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
        startActivityForResult(manager.createScreenCaptureIntent(), PROJECTION);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PROJECTION) return;
        if (result == RESULT_OK && data != null) {
            Intent service = new Intent(this, CaptureService.class);
            service.putExtra(CaptureService.EXTRA_PROJECTION, data);
            try {
                startForegroundService(service);
                status.setText("Preparando sua sessão…");
            } catch (RuntimeException failure) {
                requestingCapture = false;
                render();
                status.setText("Não foi possível iniciar. Tente novamente.");
            }
        } else {
            requestingCapture = false;
            render();
            status.setText("Autorize o compartilhamento de tela para iniciar.");
        }
    }

    private void render() {
        CaptureService.SessionState state = CaptureService.state;
        if (state.active() || state.failure()) requestingCapture = false;
        start.setVisibility(state.active() ? View.GONE : View.VISIBLE);
        start.setEnabled(!requestingCapture);
        share.setVisibility(state.active() ? View.VISIBLE : View.GONE);
        copy.setVisibility(state.active() ? View.VISIBLE : View.GONE);
        share.setEnabled(state.invitation() != null);
        copy.setEnabled(state.invitation() != null);
        stop.setVisibility(state.active() ? View.VISIBLE : View.GONE);
        stop.setEnabled(state.active());
        status.setText(requestingCapture ? "Preparando sua sessão…" : state.message());
    }

    private void shareInvite() {
        String invite = CaptureService.state.invitation();
        if (invite == null) return;
        Intent shareIntent = new Intent(Intent.ACTION_SEND);
        shareIntent.setType("text/plain");
        shareIntent.putExtra(Intent.EXTRA_TEXT, invite);
        startActivity(Intent.createChooser(shareIntent, "Enviar convite"));
    }

    private void copyInvite() {
        String invite = CaptureService.state.invitation();
        if (invite == null) return;
        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Convite do Cineminha", invite));
        Toast.makeText(this, "Convite copiado", Toast.LENGTH_SHORT).show();
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private void add(LinearLayout parent, View child, int marginTop) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(marginTop);
        parent.addView(child, params);
    }

    private TextView label(String value, float size, int color) {
        TextView text = new TextView(this);
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(color);
        text.setIncludeFontPadding(false);
        text.setLineSpacing(dp(3), 1f);
        return text;
    }

    private Button button(String value, boolean primary) {
        Button button = new Button(this);
        button.setText(value);
        button.setAllCaps(false);
        button.setTextSize(16);
        button.setTextColor(primary ? BG : TEXT);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setGravity(Gravity.CENTER);
        button.setMinHeight(dp(50));
        button.setPadding(dp(12), dp(8), dp(12), dp(8));
        GradientDrawable shape = rounded(primary ? ACCENT : Color.rgb(58, 37, 51), 12);
        button.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x38FFFFFF), shape, null));
        return button;
    }

    private GradientDrawable rounded(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
