package io.github.mangi.livegun;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends Activity {

    private static final int REQ_PICK = 1001;
    private static final int REQ_LIVE_PICK = 1002;

    private final List<Uri> pickedUris = new ArrayList<>();
    private final List<String> pickedNames = new ArrayList<>();
    private File frameDir;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private volatile boolean running = false;
    private volatile boolean scanning = false;

    private TextView tvCount;
    private TextView tvStatus;
    private TextView tvResult;
    private Button btnPick;
    private Button btnScan;
    private Button btnStart;
    private Button btnResume;
    private File lastFrameDir;
    private ProgressBar progress;
    private Spinner spFps;
    private Spinner spWidth;
    private SeekBar sbQuality;
    private TextView tvQuality;

    private int fpsMode = 0;  // 0 = 全部帧（预览里挑，不用担心存太多）
    private int maxWidth;     // 0 = 原始
    private int quality = 92;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        Ui.applyInsets(findViewById(android.R.id.content));
        bindViews();
        setupSpinners();
        loadScanCache();
        loadLastResult();
        handleIncomingIntent(getIntent());
    }

    /** 用户从相册"打开方式/分享"进来时，直接把那个文件填上。 */
    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        Uri data = intent.getData();
        if (data == null) return;
        addPicked(data);
        refreshCountLabel();

        // 调试/自动化入口：am start ... --ez auto_start true
        if (intent.getBooleanExtra("auto_start", false)) {
            tvStatus.setText("自动开始…");
            tvCount.postDelayed(this::startWork, 800);
        }
    }

    private void refreshCountLabel() {
        boolean has = !pickedUris.isEmpty();
        btnStart.setEnabled(has);
        btnStart.setAlpha(has ? 1f : 0.45f);
        if (pickedUris.isEmpty()) {
            tvCount.setText("未选择文件");
        } else if (pickedUris.size() == 1) {
            tvCount.setText("已选 1 个：" + pickedNames.get(0));
        } else {
            tvCount.setText("已选 " + pickedUris.size() + " 个文件（第一个："
                    + pickedNames.get(0) + "）");
        }
    }

    private void bindViews() {
        tvCount = findViewById(R.id.tv_count);
        tvStatus = findViewById(R.id.tv_status);
        tvResult = findViewById(R.id.tv_result);
        btnPick = findViewById(R.id.btn_pick);
        btnResume = findViewById(R.id.btn_resume);
        btnResume.setOnClickListener(v -> openLastResult());
        btnScan = findViewById(R.id.btn_scan);
        btnStart = findViewById(R.id.btn_start);
        progress = findViewById(R.id.progress);
        spFps = findViewById(R.id.sp_fps);
        spWidth = findViewById(R.id.sp_width);
        sbQuality = findViewById(R.id.sb_quality);
        tvQuality = findViewById(R.id.tv_quality);

        btnPick.setOnClickListener(v -> {
            if (!LivePickerActivity.CACHED_URIS.isEmpty()) {
                openLivePicker();
            } else {
                pickFiles();
            }
        });
        btnScan.setOnClickListener(v -> {
            if (scanning) {
                cancelled.set(true);
                btnScan.setEnabled(false);
                tvStatus.setText("正在停止…");
            } else {
                scanLivePhotos();
            }
        });
        btnStart.setOnClickListener(v -> {
            if (running) {
                cancelled.set(true);
                tvStatus.setText("正在取消…");
            } else {
                startWork();
            }
        });

        tvResult.setVisibility(View.GONE);
        progress.setVisibility(View.GONE);
        btnStart.setEnabled(false);
        btnStart.setAlpha(0.45f);

        sbQuality.setMax(40);            // 60..100
        sbQuality.setProgress(32);       // 92
        tvQuality.setText("JPEG 质量 92");
        sbQuality.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int p, boolean fromUser) {
                quality = 60 + p;
                tvQuality.setText("JPEG 质量 " + quality);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
    }

    private void setupSpinners() {
        String[] fpsItems = {
                "每个真实帧（挑帧用）",
                "每秒 15 帧",
                "每秒 10 帧",
                "每秒 5 帧",
                "每秒 2 帧",
                "每秒 1 帧"};
        int[] fpsValues = {0, 15, 10, 5, 2, 1};
        spFps.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, fpsItems));
        spFps.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                fpsMode = fpsValues[pos];
            }

            @Override
            public void onNothingSelected(AdapterView<?> p) {
            }
        });

        String[] wItems = {"原始尺寸", "限宽 1080", "限宽 720"};
        int[] wValues = {0, 1080, 720};
        spWidth.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, wItems));
        spWidth.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                maxWidth = wValues[pos];
            }

            @Override
            public void onNothingSelected(AdapterView<?> p) {
            }
        });
    }

    // ───────────────────────── 扫描相册 ─────────────────────────

    /**
     * Live 图在文件系统里就是普通 .jpg，扩展名、名字都看不出区别，
     * 只能逐个打开文件读 XMP 才知道里面有没有藏视频。
     * 这里把整个相册扫一遍，只留下真正能拆的。
     */
    private void scanLivePhotos() {
        if (running || scanning) return;

        if (!hasMediaPermission()) {
            requestMediaPermission();
            return;
        }

        scanning = true;
        cancelled.set(false);
        btnPick.setEnabled(false);
        btnStart.setEnabled(false);
        btnScan.setEnabled(true);
        btnScan.setText("停止扫描");
        tvResult.setText("");
        tvResult.setVisibility(View.GONE);
        progress.setVisibility(View.VISIBLE);
        tvStatus.setText("正在读取相册列表…");
        progress.setIndeterminate(false);
        progress.setMax(1);
        progress.setProgress(0);

        executor.execute(() -> {
            final List<Uri> foundUris = new ArrayList<>();
            final List<String> foundNames = new ArrayList<>();
            int scanned = 0;
            int total = 0;
            String err = null;
            String[] proj = {
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.DISPLAY_NAME,
                    MediaStore.Images.Media.DATA,
                    MediaStore.Images.Media.SIZE};
            // 直接在 SQL 里排掉小文件，少走一堆 IO
            String selection = MediaStore.Images.Media.MIME_TYPE
                    + " IN ('image/jpeg','image/heic','image/heif') AND "
                    + MediaStore.Images.Media.SIZE + " > " + (200 * 1024);
            try (Cursor c = getContentResolver().query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, proj,
                    selection, null, MediaStore.Images.Media.DATE_ADDED + " DESC")) {
                total = c == null ? 0 : c.getCount();
                final int totalCount = total;
                ui.post(() -> {
                    progress.setMax(Math.max(totalCount, 1));
                    tvStatus.setText("扫描中 0/" + totalCount + "，已找到 0 个 Live 图");
                });

                long lastUi = 0L;
                while (c != null && c.moveToNext()) {
                    if (cancelled.get()) break;
                    scanned++;
                    String path = c.getString(2);
                    if (path != null) {
                        File f = new File(path);
                        if (f.canRead() && MotionPhoto.find(f) != null) {
                            foundUris.add(ContentUris.withAppendedId(
                                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                                    c.getLong(0)));
                            foundNames.add(c.getString(1));
                        }
                    }
                    long now = System.currentTimeMillis();
                    if (now - lastUi >= 150) {
                        lastUi = now;
                        final int n = scanned;
                        final int hit = foundUris.size();
                        ui.post(() -> {
                            progress.setProgress(n);
                            tvStatus.setText("扫描中 " + n + "/" + totalCount
                                    + "，已找到 " + hit + " 个 Live 图");
                        });
                    }
                }
            } catch (Exception e) {
                err = e.getMessage();
            }

            final int scannedTotal = scanned;
            final int listTotal = total;
            final boolean stopped = cancelled.get();
            final String error = err;
            ui.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                scanning = false;
                cancelled.set(false);
                btnScan.setText("扫描相册，只挑出 Live 图");
                btnScan.setEnabled(true);
                btnPick.setEnabled(true);
                btnStart.setEnabled(!pickedUris.isEmpty());
                btnStart.setAlpha(pickedUris.isEmpty() ? 0.45f : 1f);
                progress.setProgress(0);
                progress.setVisibility(View.GONE);

                if (error != null) {
                    tvStatus.setText("扫描失败：" + error);
                    return;
                }
                String head = stopped
                        ? "已停止：扫了 " + scannedTotal + "/" + listTotal + " 张"
                        : "扫了 " + scannedTotal + " 张";
                if (foundUris.isEmpty()) {
                    tvStatus.setText(head + "，没找到 Live 图");
                    return;
                }
                tvStatus.setText(head + "，找到 " + foundUris.size()
                        + " 个 Live 图，自己去列表里挑");
                LivePickerActivity.CACHED_URIS.clear();
                LivePickerActivity.CACHED_URIS.addAll(foundUris);
                LivePickerActivity.CACHED_NAMES.clear();
                LivePickerActivity.CACHED_NAMES.addAll(foundNames);
                saveScanCache(foundUris, foundNames);
                openLivePicker();
            });
        });
    }

    private boolean hasMediaPermission() {
        String p = Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.READ_MEDIA_IMAGES
                : Manifest.permission.READ_EXTERNAL_STORAGE;
        return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestMediaPermission() {
        String[] need = Build.VERSION.SDK_INT >= 33
                ? new String[]{Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO}
                : new String[]{Manifest.permission.READ_EXTERNAL_STORAGE};
        try {
            requestPermissions(need, 2002);
        } catch (Exception e) {
            Toast.makeText(this, "无法申请权限：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 2002) {
            if (hasMediaPermission()) {
                tvStatus.setText("已授权，再点一次「扫描相册」");
            } else {
                tvStatus.setText("没给相册权限，扫不了。也可以直接用「选择图片 / 视频」手动选。");
            }
        }
    }

    // ───────────────────────── 选文件 ─────────────────────────

    private void pickFiles() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"});
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(i, REQ_PICK);
        } catch (Exception e) {
            Toast.makeText(this, "打不开选择器: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** 扫描结果落盘，下次进 App 不用重扫。 */
    private void saveScanCache(List<Uri> us, List<String> ns) {
        File f = new File(getFilesDir(), "scan_cache.txt");
        try (java.io.FileWriter w = new java.io.FileWriter(f)) {
            for (int i = 0; i < us.size(); i++) {
                w.write(us.get(i) + "\t" + ns.get(i) + "\n");
            }
        } catch (Exception ignored) {
        }
    }

    private void loadScanCache() {
        if (!LivePickerActivity.CACHED_URIS.isEmpty()) return;
        File f = new File(getFilesDir(), "scan_cache.txt");
        if (!f.isFile()) return;
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.InputStreamReader(new java.io.FileInputStream(f),
                        java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                int tab = line.indexOf('\t');
                if (tab <= 0) continue;
                try {
                    LivePickerActivity.CACHED_URIS.add(Uri.parse(line.substring(0, tab)));
                    LivePickerActivity.CACHED_NAMES.add(line.substring(tab + 1));
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        if (!LivePickerActivity.CACHED_URIS.isEmpty()) {
            tvCount.setText("上次扫描：" + LivePickerActivity.CACHED_URIS.size()
                    + " 个 Live 图（点「选择图片」直接挑）");
        }
    }

    /** 拆完把目录记下来，返回主界面后还能点回来。 */
    private void rememberLastResult(String dirPath) {
        if (dirPath == null) return;
        lastFrameDir = new File(dirPath);
        try (java.io.FileWriter w = new java.io.FileWriter(
                new File(getFilesDir(), "last_frame.txt"))) {
            w.write(dirPath);
        } catch (Exception ignored) {
        }
        int n = countFrames(lastFrameDir);
        if (n > 0) {
            btnResume.setVisibility(View.VISIBLE);
            btnResume.setText("继续查看上次拆解的 " + n + " 帧");
        }
    }

    private void loadLastResult() {
        File f = new File(getFilesDir(), "last_frame.txt");
        if (!f.isFile()) return;
        String p;
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.InputStreamReader(new java.io.FileInputStream(f),
                        java.nio.charset.StandardCharsets.UTF_8))) {
            p = r.readLine();
        } catch (Exception e) {
            return;
        }
        if (p == null || p.trim().isEmpty()) return;
        File d = new File(p.trim());
        if (!d.isDirectory()) return;
        int n = countFrames(d);
        if (n <= 0) return;
        lastFrameDir = d;
        btnResume.setVisibility(View.VISIBLE);
        btnResume.setText("继续查看上次拆解的 " + n + " 帧");
    }

    private void openLastResult() {
        if (lastFrameDir == null || !lastFrameDir.isDirectory()) {
            btnResume.setVisibility(View.GONE);
            Toast.makeText(this, "上次的结果已经不在了", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Intent i = new Intent(this, PreviewActivity.class);
            i.putExtra("dir", lastFrameDir.getAbsolutePath());
            i.putExtra("title", "上次拆解");
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(this, "打不开: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private static int countFrames(File d) {
        File[] fs = d.listFiles();
        if (fs == null) return 0;
        int n = 0;
        for (File f : fs) {
            String s = f.getName().toLowerCase(Locale.US);
            if (s.endsWith(".jpg") || s.endsWith(".png")) n++;
        }
        return n;
    }

    private static void deleteTree(File f) {
        if (f == null) return;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) deleteTree(k);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private void openLivePicker() {
        if (LivePickerActivity.CACHED_URIS.isEmpty()) {
            Toast.makeText(this, "还没有扫描结果，先点「扫描相册」", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            startActivityForResult(new Intent(this, LivePickerActivity.class),
                    REQ_LIVE_PICK);
        } catch (Exception e) {
            Toast.makeText(this, "打不开列表: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode == REQ_LIVE_PICK) {
            if (resultCode == RESULT_OK && data != null) {
                ArrayList<String> us = data.getStringArrayListExtra("uris");
                ArrayList<String> ns = data.getStringArrayListExtra("names");
                if (us != null && !us.isEmpty()) {
                    pickedUris.clear();
                    pickedNames.clear();
                    for (int i = 0; i < us.size(); i++) {
                        pickedUris.add(Uri.parse(us.get(i)));
                        pickedNames.add(ns != null && i < ns.size() ? ns.get(i) : "file");
                    }
                    refreshCountLabel();
                    tvStatus.setText("已选 " + us.size() + " 个 Live 图，点「开始拆帧」");
                }
            }
            return;
        }

        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) return;

        pickedUris.clear();
        pickedNames.clear();

        if (data.getClipData() != null) {
            int n = data.getClipData().getItemCount();
            for (int i = 0; i < n; i++) {
                Uri u = data.getClipData().getItemAt(i).getUri();
                if (u != null) addPicked(u);
            }
        } else if (data.getData() != null) {
            addPicked(data.getData());
        }

        if (pickedUris.isEmpty()) {
            tvCount.setText("未选择文件");
        } else {
            refreshCountLabel();
        }
        tvResult.setText("");
    }

    private void addPicked(Uri u) {
        pickedUris.add(u);
        pickedNames.add(queryName(u));
    }

    private String queryName(Uri u) {
        try (Cursor c = getContentResolver().query(u, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String n = c.getString(idx);
                    if (n != null && !n.isEmpty()) return n;
                }
            }
        } catch (Exception ignored) {
        }
        String last = u.getLastPathSegment();
        return last == null ? "file" : last;
    }

    // ───────────────────────── 主流程 ─────────────────────────

    private void startWork() {
        if (pickedUris.isEmpty()) {
            Toast.makeText(this, "先选图片或视频", Toast.LENGTH_SHORT).show();
            return;
        }
        running = true;
        cancelled.set(false);
        btnStart.setText("取消");
        btnPick.setEnabled(false);
        btnScan.setEnabled(false);
        tvResult.setVisibility(View.GONE);
        progress.setVisibility(View.VISIBLE);
        progress.setIndeterminate(false);
        progress.setMax(pickedUris.size() * 100);
        progress.setProgress(0);
        tvResult.setText("");
        tvStatus.setText("准备中…");

        final List<Uri> uris = new ArrayList<>(pickedUris);
        final List<String> names = new ArrayList<>(pickedNames);
        executor.execute(() -> doWork(uris, names));
    }

    private void doWork(List<Uri> uris, List<String> names) {
        int totalFiles = uris.size();
        int outFrames = 0;
        StringBuilder log = new StringBuilder();

        // 帧先全部写进 App 私有缓存，等用户在预览页挑完再进相册
        File framesRoot = new File(getFilesDir(), "frames");
        File[] olds = framesRoot.listFiles();
        if (olds != null) {
            for (File d : olds) deleteTree(d);
        }
        frameDir = new File(framesRoot, String.valueOf(System.currentTimeMillis()));
        frameDir.mkdirs();
        File manifest = new File(frameDir, "manifest.txt");

        for (int i = 0; i < totalFiles; i++) {
            if (cancelled.get()) break;
            Uri uri = uris.get(i);
            String name = names.get(i);
            String base = stripExt(name);
            final int fileIdx = i;
            postStatus("处理 " + (i + 1) + "/" + totalFiles + "：" + name);

            File tmp = new File(getCacheDir(), "src_" + i);
            File emb = new File(getCacheDir(), "emb_" + i + ".mp4");
            try {
                cleanTarget(base);
                copyTo(uri, tmp);

                String mime = getContentResolver().getType(uri);
                boolean isVideo = mime != null && mime.startsWith("video/");
                if (!isVideo && !looksLikeVideoExt(name)) {
                    MotionPhoto.Emb e = MotionPhoto.find(tmp);
                    if (e == null) {
                        log.append("跳过 ").append(name).append("：不是 Live 图\n");
                        postStatus("跳过 " + name + "（不是 Live 图）");
                        updateProgress((fileIdx + 1) * 100, totalFiles);
                        continue;
                    }
                    MotionPhoto.extract(tmp, e, emb);
                } else {
                    emb = tmp;
                }

                final int[] saved = {0};
                final long[] lastPts = {Long.MIN_VALUE};
                final long minGap = fpsMode == 0 ? 0 : 1_000_000L / fpsMode;

                FrameDecoder.decode(emb, (idx, tot, pts, bmp) -> {
                    if (cancelled.get()) return false;
                    if (minGap > 0 && lastPts[0] != Long.MIN_VALUE
                            && pts - lastPts[0] < minGap) {
                        return true;
                    }
                    lastPts[0] = pts;
                    Bitmap toSave = bmp;
                    if (maxWidth > 0 && bmp.getWidth() > maxWidth) {
                        int nh = Math.max(1, bmp.getHeight() * maxWidth / bmp.getWidth());
                        toSave = Bitmap.createScaledBitmap(bmp, maxWidth, nh, true);
                    }
                    try {
                        int n = saved[0] + 1;
                        String fn = String.format(Locale.US, "%04d.jpg", n);
                        File outFile = new File(frameDir, fn);
                        try (FileOutputStream fos = new FileOutputStream(outFile)) {
                            if (!toSave.compress(Bitmap.CompressFormat.JPEG, quality, fos)) {
                                throw new IOException("JPEG 编码失败");
                            }
                        }
                        appendManifest(manifest, fn, base, n);
                        saved[0]++;
                    } catch (IOException ex) {
                        log.append("写入失败：").append(ex.getMessage()).append("\n");
                        return false;
                    } finally {
                        if (toSave != bmp) toSave.recycle();
                    }
                    int pct = tot > 0 ? (int) ((long) idx * 100 / tot) : 0;
                    updateProgress(fileIdx * 100 + Math.min(pct, 99), totalFiles);
                    return true;
                });

                outFrames += saved[0];
                log.append(name).append(" → ").append(saved[0]).append(" 帧\n");
                updateProgress((fileIdx + 1) * 100, totalFiles);
            } catch (Exception ex) {
                log.append("失败 ").append(name).append("：")
                        .append(ex.getMessage()).append("\n");
                updateProgress((fileIdx + 1) * 100, totalFiles);
            } finally {
                tmp.delete();
                if (emb != tmp) emb.delete();
            }
        }

        final boolean wasCancelled = cancelled.get();
        final int total = outFrames;
        final String text = log.toString();
        final String dirPath = frameDir == null ? null : frameDir.getAbsolutePath();
        final String previewTitle = names.isEmpty() ? ""
                : (names.size() == 1 ? stripExt(names.get(0))
                : names.size() + " 个文件");
        ui.post(() -> {
            if (isFinishing() || isDestroyed()) return;
            running = false;
            btnStart.setText("开始拆帧");
            btnStart.setEnabled(!pickedUris.isEmpty());
            btnStart.setAlpha(pickedUris.isEmpty() ? 0.45f : 1f);
            btnPick.setEnabled(true);
            btnScan.setEnabled(true);
            progress.setVisibility(View.GONE);
            progress.setIndeterminate(false);
            tvStatus.setText(wasCancelled ? "已取消" : "完成");
            tvResult.setText(text
                    + (total > 0
                    ? "\n共 " + total + " 帧，去预览里挑要保存的"
                    : "\n没有产出任何帧"));
            tvResult.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);

            if (total > 0 && dirPath != null && !wasCancelled) {
                rememberLastResult(dirPath);
                try {
                    Intent pi = new Intent(this, PreviewActivity.class);
                    pi.putExtra("dir", dirPath);
                    pi.putExtra("title", previewTitle);
                    startActivity(pi);
                } catch (Exception ignored) {
                }
            }
        });
    }

    private void appendManifest(File manifest, String fn, String base, int idx) {
        try (java.io.FileWriter w = new java.io.FileWriter(manifest, true)) {
            w.write(fn + "\t" + base + "\t" + idx + "\n");
        } catch (IOException ignored) {
        }
    }

    /**
     * 清掉同名目录里上次拆出来的帧。
     * 先查再逐条删，比一条 SQL 批量删可靠 —— 批量删在部分机型上会静默失败，
     * 结果就是相册里堆出 frame_0001 (1).jpg、frame_0001 (2).jpg……
     */
    private void cleanTarget(String base) {
        String prefix = "Pictures/LivePhotoFrames/" + base;
        List<Uri> olds = new ArrayList<>();
        try (Cursor c = getContentResolver().query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.Images.Media._ID},
                MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?",
                new String[]{prefix + "%"}, null)) {
            while (c != null && c.moveToNext()) {
                olds.add(ContentUris.withAppendedId(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0)));
            }
        } catch (Exception ignored) {
        }
        for (Uri u : olds) {
            try {
                getContentResolver().delete(u, null, null);
            } catch (Exception ignored) {
            }
        }
    }

    private void updateProgress(int value, int totalFiles) {
        ui.post(() -> {
            progress.setProgress(Math.min(value, totalFiles * 100));
        });
    }

    private void postStatus(String s) {
        ui.post(() -> tvStatus.setText(s));
    }

    // ───────────────────────── IO ─────────────────────────

    private void copyTo(Uri uri, File dst) throws IOException {
        try (InputStream in = getContentResolver().openInputStream(uri);
             OutputStream out = new FileOutputStream(dst)) {
            if (in == null) throw new IOException("读不到文件");
            byte[] buf = new byte[128 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (cancelled.get()) break;
                out.write(buf, 0, n);
            }
        }
    }

    private Uri saveJpeg(Bitmap bmp, String dir, int idx) throws IOException {
        String fileName = String.format(Locale.US, "frame_%04d.jpg", idx);
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
        cv.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
        cv.put(MediaStore.MediaColumns.RELATIVE_PATH,
                "Pictures/LivePhotoFrames/" + dir);
        cv.put(MediaStore.MediaColumns.IS_PENDING, 1);

        Uri out = getContentResolver()
                .insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
        if (out == null) throw new IOException("无法在相册创建文件");

        boolean ok = false;
        try (OutputStream os = getContentResolver().openOutputStream(out)) {
            if (os == null) throw new IOException("打开输出流失败");
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, quality, os)) {
                throw new IOException("JPEG 编码失败");
            }
            ok = true;
        } finally {
            if (ok) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                getContentResolver().update(out, done, null, null);
            } else {
                getContentResolver().delete(out, null, null);
            }
        }
        return out;
    }

    // ───────────────────────── 小工具 ─────────────────────────

    private static String stripExt(String name) {
        int i = name.lastIndexOf('.');
        return i > 0 ? name.substring(0, i) : name;
    }

    private static boolean looksLikeVideoExt(String name) {
        String n = name.toLowerCase(Locale.US);
        return n.endsWith(".mp4") || n.endsWith(".mov") || n.endsWith(".m4v")
                || n.endsWith(".3gp") || n.endsWith(".mkv");
    }

    @Override
    protected void onDestroy() {
        cancelled.set(true);
        executor.shutdownNow();
        super.onDestroy();
    }
}
