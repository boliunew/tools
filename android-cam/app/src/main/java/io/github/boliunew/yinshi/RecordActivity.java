package io.github.boliunew.yinshi;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraEffect;
import androidx.camera.core.CameraInfo;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.FocusMeteringAction;
import androidx.camera.core.MeteringPoint;
import androidx.camera.core.Preview;
import androidx.camera.core.UseCaseGroup;
import androidx.camera.core.ZoomState;
import androidx.camera.core.resolutionselector.AspectRatioStrategy;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.effects.OverlayEffect;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.video.FallbackStrategy;
import androidx.camera.video.MediaStoreOutputOptions;
import androidx.camera.video.PendingRecording;
import androidx.camera.video.Quality;
import androidx.camera.video.QualitySelector;
import androidx.camera.video.Recorder;
import androidx.camera.video.Recording;
import androidx.camera.video.VideoCapabilities;
import androidx.camera.video.VideoCapture;
import androidx.camera.video.VideoRecordEvent;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;

import com.google.common.util.concurrent.ListenableFuture;

import java.io.ByteArrayOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 🎬 原生录像：CameraX 直接用手机相机录 MP4（H.264），开启视频防抖；
 * 水印用 OverlayEffect 逐帧画进预览和视频（Watermark 照搬页面样式）；
 * 直接存进相册 DCIM/印时，不用转码。双指缩放、点按对焦、补光灯、音量键开始 / 停止。
 * 结果回给 MainActivity（uri、名字、缩略图），再交给页面放进「本次拍摄」。
 */
public class RecordActivity extends ComponentActivity {
    static final String EXTRA_CFG = "cfg", EXTRA_RES = "res";

    private PreviewView view;
    private TextView timer, hint, recBtn, torchBtn;
    private Camera camera;
    private VideoCapture<Recorder> videoCapture;
    private Recording recording;
    private OverlayEffect effect;
    private Watermark wm;
    private boolean torch = false, finishing = false;
    private final Handler main = new Handler(Looper.getMainLooper());

    private int dp(float v) { return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics())); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        wm = new Watermark(getIntent().getStringExtra(EXTRA_CFG));

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        view = new PreviewView(this);
        view.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        view.setScaleType(PreviewView.ScaleType.FIT_CENTER);   // 看到的就是录下来的完整画面
        root.addView(view, new FrameLayout.LayoutParams(-1, -1));

        timer = pill("🎬 原生录像 · 准备中…", 0xCC1D221E);
        FrameLayout.LayoutParams tl = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        tl.topMargin = dp(44);
        root.addView(timer, tl);

        TextView close = pill("↩️ 返回", 0x991D221E);
        FrameLayout.LayoutParams cl = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
        cl.topMargin = dp(44); cl.leftMargin = dp(14);
        root.addView(close, cl);
        close.setOnClickListener(v -> { if (recording == null) cancel(); else toast("录像中，先停止再返回"); });

        torchBtn = pill("🔦", 0x991D221E);
        FrameLayout.LayoutParams fl = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        fl.topMargin = dp(44); fl.rightMargin = dp(14);
        root.addView(torchBtn, fl);
        torchBtn.setOnClickListener(v -> {
            if (camera == null || !camera.getCameraInfo().hasFlashUnit()) { toast("这个镜头没有补光灯"); return; }
            torch = !torch; camera.getCameraControl().enableTorch(torch);
            torchBtn.setBackground(round(torch ? 0xFFE0A63B : 0x991D221E, dp(20)));
        });

        recBtn = new TextView(this);
        recBtn.setGravity(Gravity.CENTER);
        setRecLook(false);
        FrameLayout.LayoutParams rl = new FrameLayout.LayoutParams(dp(78), dp(78), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        rl.bottomMargin = dp(54);
        root.addView(recBtn, rl);
        recBtn.setOnClickListener(v -> toggle());

        hint = new TextView(this);
        hint.setTextColor(0xCCFFFFFF);
        hint.setTextSize(12);
        hint.setText("双指缩放 · 点画面对焦 · 音量键开始 / 停止");
        FrameLayout.LayoutParams hl = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        hl.bottomMargin = dp(20);
        root.addView(hint, hl);
        setContentView(root);

        ScaleGestureDetector sg = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector d) {
                if (camera == null) return false;
                ZoomState z = camera.getCameraInfo().getZoomState().getValue();
                float cur = z == null ? 1f : z.getZoomRatio();
                camera.getCameraControl().setZoomRatio(cur * d.getScaleFactor());
                return true;
            }
        });
        view.setOnTouchListener((v, e) -> {
            sg.onTouchEvent(e);
            if (e.getAction() == MotionEvent.ACTION_UP && !sg.isInProgress() && e.getPointerCount() == 1 && camera != null) {
                MeteringPoint pt = view.getMeteringPointFactory().createPoint(e.getX(), e.getY());
                camera.getCameraControl().startFocusAndMetering(new FocusMeteringAction.Builder(pt).build());
                v.performClick();
            }
            return true;
        });

        startCamera();
    }

    private TextView pill(String t, int bg) {
        TextView v = new TextView(this);
        v.setText(t);
        v.setTextColor(Color.WHITE);
        v.setTextSize(15);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setPadding(dp(14), dp(8), dp(14), dp(8));
        v.setBackground(round(bg, dp(20)));
        return v;
    }

    private static GradientDrawable round(int color, float r) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(r);
        return g;
    }

    /** 白圈红点（待机）/ 白圈红色圆角方块（录像中） */
    private void setRecLook(boolean rec) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(rec ? 0xFFFFFFFF : 0xFFC8473A);
        g.setStroke(dp(5), rec ? 0xFFC8473A : 0xFFFFFFFF);
        recBtn.setBackground(g);
        recBtn.setText(rec ? "■" : "");
        recBtn.setTextColor(0xFFC8473A);
        recBtn.setTextSize(26);
    }

    private String res() { String r = getIntent().getStringExtra(EXTRA_RES); return r == null ? "1080" : r; }

    /** 防抖档位：std 标准 / strong 增强（预览防抖，Android 13+）/ wide 超稳（超广角 + 增强防抖） */
    private String stab() {
        try { return new org.json.JSONObject(getIntent().getStringExtra(EXTRA_CFG)).optString("stab", "strong"); }
        catch (Exception e) { return "strong"; }
    }

    private void startCamera() {
        ListenableFuture<ProcessCameraProvider> f = ProcessCameraProvider.getInstance(this);
        f.addListener(() -> {
            try {
                ProcessCameraProvider provider = f.get();
                CameraSelector sel = CameraSelector.DEFAULT_BACK_CAMERA;
                List<CameraInfo> infos = sel.filter(provider.getAvailableCameraInfos());
                if (infos.isEmpty()) { fail("找不到后置摄像头"); return; }
                String mode = stab();
                try {
                    bind(provider, sel, infos.get(0), !"std".equals(mode), mode);
                } catch (Exception first) {
                    // 有的手机「增强防抖 + 水印」组合绑不上：退回标准防抖再试一次
                    bind(provider, sel, infos.get(0), false, mode);
                }
            } catch (Exception e) {
                fail("原生相机打不开：" + e.getMessage());
            }
        }, ContextCompat.getMainExecutor(this));
    }

    private void bind(ProcessCameraProvider provider, CameraSelector sel, CameraInfo info, boolean wantPreviewStab, String mode) {
        String r = res();
        Quality q = "2160".equals(r) ? Quality.UHD : "720".equals(r) ? Quality.HD : Quality.FHD;
        int bps = "2160".equals(r) ? 45_000_000 : "720".equals(r) ? 8_000_000 : 18_000_000;
        Recorder recorder = new Recorder.Builder()
                .setQualitySelector(QualitySelector.from(q, FallbackStrategy.lowerQualityOrHigherThan(q)))
                .setTargetVideoEncodingBitRate(bps)
                .build();
        boolean vStab = Recorder.getVideoCapabilities(info).isStabilizationSupported();
        boolean pStab = wantPreviewStab && Preview.getPreviewCapabilities(info).isStabilizationSupported();
        VideoCapture.Builder<Recorder> vb = new VideoCapture.Builder<>(recorder);
        if (vStab || pStab) vb.setVideoStabilizationEnabled(true);
        videoCapture = vb.build();

        Preview.Builder pb = new Preview.Builder()
                .setResolutionSelector(new ResolutionSelector.Builder()
                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY).build());
        // 增强防抖：预览防抖模式（PREVIEW_STABILIZATION），预览和视频一起稳，比标准电子防抖强
        if (pStab) pb.setPreviewStabilizationEnabled(true);
        Preview preview = pb.build();
        preview.setSurfaceProvider(view.getSurfaceProvider());

        // 水印：画进预览和视频（每一帧都画，时间带秒）
        if (effect != null) effect.close();
        effect = new OverlayEffect(CameraEffect.PREVIEW | CameraEffect.VIDEO_CAPTURE, 0, main, t -> { });
        effect.setOnDrawListener(frame -> {
            Canvas c = frame.getOverlayCanvas();
            c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);
            int w = frame.getSize().getWidth(), h = frame.getSize().getHeight(), rot = frame.getRotationDegrees();
            c.save();
            // 缓冲区是传感器方向，把画布转成「正着拿手机看到的方向」再画字
            int W = w, H = h;
            if (rot == 90) { c.translate(0, h); c.rotate(-90); W = h; H = w; }
            else if (rot == 180) { c.translate(w, h); c.rotate(180); }
            else if (rot == 270) { c.translate(w, 0); c.rotate(90); W = h; H = w; }
            if (frame.isMirroring()) { c.translate(W, 0); c.scale(-1, 1); }
            // 视频是 9:16，相机给的画布可能是 3:4：只在最终视频看得到的中间那块里画，
            // 不然左右会被裁掉、字也会偏大
            float A = 9f / 16f, cw = W, ch = H, ox = 0, oy = 0;
            if ((float) W / H > A) { cw = H * A; ox = (W - cw) / 2f; }
            else { ch = W / A; oy = (H - ch) / 2f; }
            c.translate(ox, oy);
            c.clipRect(0, 0, cw, ch);
            wm.draw(c, Math.round(cw), Math.round(ch));
            c.restore();
            return true;
        });

        UseCaseGroup group = new UseCaseGroup.Builder()
                .addUseCase(preview)
                .addUseCase(videoCapture)
                .addEffect(effect)
                .build();
        provider.unbindAll();
        camera = provider.bindToLifecycle(this, sel, group);

        // 超稳：切到超广角（变焦 0.6× 左右），手抖在画面里显得小很多，再叠加防抖
        String wideNote = "";
        if ("wide".equals(mode)) {
            ZoomState z = camera.getCameraInfo().getZoomState().getValue();
            float min = z == null ? 1f : z.getMinZoomRatio();
            if (min < 0.95f) { camera.getCameraControl().setZoomRatio(Math.max(min, 0.6f)); wideNote = "超广角 · "; }
            else wideNote = "（此手机不开放超广角）";
        }
        String st = pStab ? "增强防抖" : (vStab ? "标准防抖" : "无防抖");
        timer.setText("🎬 " + label(r) + " · " + ("wide".equals(mode) && wideNote.startsWith("超") ? wideNote + st : st + wideNote));
    }

    private static String label(String r) { return "2160".equals(r) ? "4K" : "720".equals(r) ? "720p" : "1080p"; }

    @SuppressLint("MissingPermission")
    private void toggle() {
        if (videoCapture == null) return;
        if (recording != null) { recording.stop(); recBtn.setEnabled(false); timer.setText("⏳ 正在保存…"); return; }

        String name = "VID_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".mp4";
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        cv.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
        if (Build.VERSION.SDK_INT >= 29) cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/印时");
        MediaStoreOutputOptions out = new MediaStoreOutputOptions.Builder(getContentResolver(), MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
                .setContentValues(cv).build();

        PendingRecording pr = videoCapture.getOutput().prepareRecording(this, out);
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) pr = pr.withAudioEnabled();
        recording = pr.start(ContextCompat.getMainExecutor(this), ev -> {
            if (ev instanceof VideoRecordEvent.Start) {
                setRecLook(true);
                hint.setText("录像中 · 再按一下停止");
            } else if (ev instanceof VideoRecordEvent.Status) {
                long s = ev.getRecordingStats().getRecordedDurationNanos() / 1_000_000_000L;
                long mb = ev.getRecordingStats().getNumBytesRecorded() / (1024 * 1024);
                timer.setText(String.format(Locale.US, "🔴 %02d:%02d · %d MB", s / 60, s % 60, mb));
            } else if (ev instanceof VideoRecordEvent.Finalize) {
                VideoRecordEvent.Finalize fin = (VideoRecordEvent.Finalize) ev;
                recording = null;
                Uri uri = fin.getOutputResults().getOutputUri();
                if (fin.hasError() && fin.getError() != VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE || uri == Uri.EMPTY) {
                    toast("录像失败（" + fin.getError() + "）");
                    setRecLook(false); recBtn.setEnabled(true);
                    timer.setText("🎬 原生录像");
                    return;
                }
                done(uri, name);
            }
        });
    }

    private void done(Uri uri, String name) {
        finishing = true;
        String thumb = "";
        try {
            MediaMetadataRetriever r = new MediaMetadataRetriever();
            r.setDataSource(this, uri);
            Bitmap bm = r.getFrameAtTime(0);
            r.release();
            if (bm != null) {
                float k = 360f / Math.max(bm.getWidth(), bm.getHeight());
                Bitmap sm = Bitmap.createScaledBitmap(bm, Math.round(bm.getWidth() * k), Math.round(bm.getHeight() * k), true);
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                sm.compress(Bitmap.CompressFormat.JPEG, 80, o);
                thumb = "data:image/jpeg;base64," + Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP);
            }
        } catch (Exception ignored) { }
        Intent data = new Intent();
        data.putExtra("uri", uri.toString());
        data.putExtra("name", name);
        data.putExtra("thumb", thumb);
        setResult(RESULT_OK, data);
        finish();
    }

    private void fail(String msg) {
        Intent data = new Intent();
        data.putExtra("error", msg);
        setResult(RESULT_CANCELED, data);
        finish();
    }

    private void cancel() {
        setResult(RESULT_CANCELED, new Intent());
        finish();
    }

    private void toast(String m) { Toast.makeText(this, m, Toast.LENGTH_SHORT).show(); }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        if (k == KeyEvent.KEYCODE_VOLUME_DOWN || k == KeyEvent.KEYCODE_VOLUME_UP) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0 && recBtn.isEnabled()) toggle();
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    public void onBackPressed() {
        if (recording != null) { toast("录像中，先停止再返回"); return; }
        cancel();
    }

    @Override
    protected void onStop() {
        // 切到后台：正在录就停下并保存（不然会丢）
        if (recording != null && !finishing) recording.stop();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (effect != null) effect.close();
        super.onDestroy();
    }
}
