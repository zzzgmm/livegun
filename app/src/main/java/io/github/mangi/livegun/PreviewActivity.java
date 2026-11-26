package io.github.mangi.livegun;

import android.app.Activity;
import android.content.ContentUris;
import android.content.ContentValues;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.GestureDetector;
import android.provider.MediaStore;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 拆帧结果预览：网格显示每一帧，勾选想要的，只把选中的写进相册。
 */
public class PreviewActivity extends Activity {

    private static class Item {
        File file;
        String base;
        int idx;
        boolean selected;
    }

    private final List<Item> items = new ArrayList<>();
    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    private final Handler ui = new Handler(Looper.getMainLooper());

    private File frameDir;
    private android.app.Dialog fullDialog;
    private ImageView fullImage;
    private TextView fullCounter;
    private int fullIndex = -1;
    private boolean saved = false;
    private volatile boolean saving = false;

    private TextView tvTitle;
    private TextView tvSelected;
    private Button btnSave;
    private Button btnSelectAll;
    private GridView grid;
    private ThumbAdapter adapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_preview);
        Ui.applyInsets(findViewById(android.R.id.content));

        String dir = getIntent().getStringExtra("dir");
        String title = getIntent().getStringExtra("title");
        frameDir = dir == null ? null : new File(dir);

        // Intent 没带参数（或路径失效）时，退回到 cache/frames 下最新的那个目录
        if (frameDir == null || !frameDir.isDirectory()) {
            File base = new File(getFilesDir(), "frames");
            File[] dirs = base.listFiles();
            if (dirs != null) {
                java.util.Arrays.sort(dirs,
                        (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                for (File d : dirs) {
                    if (d.isDirectory()) {
                        frameDir = d;
                        break;
                    }
                }
            }
        }

        tvTitle = findViewById(R.id.tv_preview_title);
        tvSelected = findViewById(R.id.tv_selected);
        btnSave = findViewById(R.id.btn_save);
        btnSelectAll = findViewById(R.id.btn_select_all);
        grid = findViewById(R.id.grid);

        loadItems();

        tvTitle.setText((title == null || title.isEmpty() ? "" : title + " · ")
                + items.size() + " 帧（点选后保存）");

        adapter = new ThumbAdapter();
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((parent, view, position, id) -> toggle(position));
        grid.setOnItemLongClickListener((parent, view, position, id) -> {
            showFull(position);
            return true;
        });

        findViewById(R.id.btn_preview_back).setOnClickListener(v -> finish());
        btnSelectAll.setOnClickListener(v -> toggleSelectAll());
        btnSave.setOnClickListener(v -> saveSelected());

        updateSelectedLabel();

        // 自动化测试用：进来就全选并保存
        if (getIntent().getBooleanExtra("autosave", false)) {
            for (Item it : items) it.selected = true;
            adapter.notifyDataSetChanged();
            updateSelectedLabel();
            btnSave.postDelayed(this::saveSelected, 600);
        }
    }

    // ───────────────────────── 载入 ─────────────────────────

    private void loadItems() {
        if (frameDir == null || !frameDir.isDirectory()) return;
        File manifest = new File(frameDir, "manifest.txt");
        Set<String> known = new HashSet<>();

        if (manifest.isFile()) {
            try (java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new FileInputStream(manifest),
                            java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    String[] parts = line.split("\t");
                    if (parts.length < 3) continue;
                    File f = new File(frameDir, parts[0]);
                    if (!f.isFile()) continue;
                    Item it = new Item();
                    it.file = f;
                    it.base = parts[1];
                    try {
                        it.idx = Integer.parseInt(parts[2]);
                    } catch (NumberFormatException e) {
                        it.idx = items.size() + 1;
                    }
                    items.add(it);
                    known.add(f.getName());
                }
            } catch (IOException ignored) {
            }
        }

        // manifest 缺失或不全时，退化成直接列目录
        File[] all = frameDir.listFiles();
        if (all != null) {
            java.util.Arrays.sort(all);
            for (File f : all) {
                if (!f.isFile()) continue;
                String n = f.getName().toLowerCase(Locale.US);
                if (!n.endsWith(".jpg") && !n.endsWith(".png")) continue;
                if (known.contains(f.getName())) continue;
                Item it = new Item();
                it.file = f;
                it.base = frameDir.getName();
                it.idx = items.size() + 1;
                items.add(it);
            }
        }

        android.util.Log.d("LiveGun", "loadItems dir=" + frameDir
                + " exists=" + frameDir.exists()
                + " isDir=" + frameDir.isDirectory()
                + " readable=" + frameDir.canRead()
                + " listLen=" + (all == null ? -1 : all.length)
                + " manifest=" + manifest.isFile()
                + " items=" + items.size());
    }

    // ───────────────────────── 选择 ─────────────────────────

    private void toggle(int position) {
        if (position < 0 || position >= items.size()) return;
        items.get(position).selected = !items.get(position).selected;
        adapter.notifyDataSetChanged();
        updateSelectedLabel();
    }

    private void toggleSelectAll() {
        int count = 0;
        for (Item it : items) if (it.selected) count++;
        boolean selectAll = count < items.size();
        for (Item it : items) it.selected = selectAll;
        btnSelectAll.setText(selectAll ? "全不选" : "全选");
        adapter.notifyDataSetChanged();
        updateSelectedLabel();
    }

    private int selectedCount() {
        int n = 0;
        for (Item it : items) if (it.selected) n++;
        return n;
    }

    private void updateSelectedLabel() {
        int n = selectedCount();
        tvSelected.setText(n == 0 ? "未选择" : "已选 " + n + " / " + items.size() + " 帧");
        btnSave.setEnabled(n > 0 && !saving);
        btnSave.setText(n == 0 ? "保存选中" : "保存 " + n + " 帧");
    }

    // ───────────────────────── 保存 ─────────────────────────

    private void saveSelected() {
        if (saving) return;
        int n = selectedCount();
        if (n == 0) {
            Toast.makeText(this, "先点选要保存的帧", Toast.LENGTH_SHORT).show();
            return;
        }
        saving = true;
        btnSave.setEnabled(false);
        tvSelected.setText("保存中…");

        final List<Item> picks = new ArrayList<>();
        for (Item it : items) if (it.selected) picks.add(it);

        pool.execute(() -> {
            int ok = 0;
            String err = null;
            // 先清掉同名的旧结果，避免相册里堆 (1) (2)
            Set<String> bases = new HashSet<>();
            for (Item it : picks) bases.add(it.base);
            for (String b : bases) cleanTarget(b);

            for (Item it : picks) {
                try {
                    saveOne(it);
                    ok++;
                } catch (Exception e) {
                    err = e.getMessage();
                }
            }
            final int done = ok;
            final String error = err;
            ui.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                saving = false;
                saved = done > 0;
                updateSelectedLabel();
                if (done == 0) {
                    tvSelected.setText("保存失败：" + error);
                    return;
                }
                Toast.makeText(this,
                        "已保存 " + done + " 帧到相册（Pictures/LivePhotoFrames）",
                        Toast.LENGTH_LONG).show();
                finish();
            });
        });
    }

    private void saveOne(Item it) throws IOException {
        Bitmap bmp = BitmapFactory.decodeFile(it.file.getAbsolutePath());
        if (bmp == null) throw new IOException("解码失败 " + it.file.getName());
        try {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME,
                    String.format(Locale.US, "frame_%04d.jpg", it.idx));
            cv.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    "Pictures/LivePhotoFrames/" + it.base);
            cv.put(MediaStore.MediaColumns.IS_PENDING, 1);

            Uri out = getContentResolver()
                    .insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
            if (out == null) throw new IOException("无法在相册创建文件");

            boolean ok = false;
            try (OutputStream os = getContentResolver().openOutputStream(out)) {
                if (os == null) throw new IOException("打开输出流失败");
                if (!bmp.compress(Bitmap.CompressFormat.JPEG, 95, os)) {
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
        } finally {
            bmp.recycle();
        }
    }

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

    // ───────────────────────── 缩略图 ─────────────────────────

    private class ThumbAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Object getItem(int position) {
            return items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View v = convertView;
            if (v == null) {
                v = getLayoutInflater().inflate(R.layout.item_frame, parent, false);
            }
            ImageView img = v.findViewById(R.id.item_img);
            TextView idx = v.findViewById(R.id.item_index);
            TextView check = v.findViewById(R.id.item_check);

            Item it = items.get(position);
            idx.setText(String.valueOf(it.idx));
            check.setVisibility(it.selected ? View.VISIBLE : View.GONE);
            img.setAlpha(1f);           // 不要淡化未选中项，会看着像泛白

            final ImageView target = img;
            final int want = position;
            target.setTag(want);
            target.setImageDrawable(null);
            target.setBackgroundColor(0xFFEDEFF2);

            pool.execute(() -> {
                Bitmap bmp = loadThumb(it.file, 360);
                ui.post(() -> {
                    if (target.getTag() instanceof Integer
                            && (Integer) target.getTag() == want && bmp != null) {
                        target.setImageBitmap(bmp);
                        target.setBackgroundColor(0x00000000);
                    }
                });
            });
            return v;
        }
    }

    /** 全屏看大图，左右滑切换上一张/下一张，单击关闭。 */
    private void showFull(int position) {
        if (position < 0 || position >= items.size()) return;

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);

        fullImage = new ImageView(this);
        fullImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
        fullImage.setBackgroundColor(0xFF000000);
        root.addView(fullImage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        fullCounter = new TextView(this);
        fullCounter.setTextColor(0xFFFFFFFF);
        fullCounter.setTextSize(13);
        fullCounter.setGravity(Gravity.CENTER);
        fullCounter.setBackgroundColor(0x66000000);
        fullCounter.setPadding(28, 10, 28, 10);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        cp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        cp.topMargin = 60;
        root.addView(fullCounter, cp);

        final android.app.Dialog d = new android.app.Dialog(
                this, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        fullDialog = d;

        GestureDetector gd = new GestureDetector(this,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onDown(MotionEvent e) {
                        return true;
                    }

                    @Override
                    public boolean onFling(MotionEvent e1, MotionEvent e2,
                                           float vx, float vy) {
                        if (e1 == null || e2 == null) return false;
                        float dx = e2.getX() - e1.getX();
                        float dy = e2.getY() - e1.getY();
                        if (Math.abs(dx) < 80 || Math.abs(dx) < Math.abs(dy)) {
                            return false;
                        }
                        if (dx < 0) {
                            showFullAt(fullIndex + 1);
                        } else {
                            showFullAt(fullIndex - 1);
                        }
                        return true;
                    }

                    @Override
                    public boolean onSingleTapConfirmed(MotionEvent e) {
                        d.dismiss();
                        return true;
                    }
                });

        root.setOnTouchListener((v, e) -> gd.onTouchEvent(e));

        d.setContentView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        d.show();

        showFullAt(position);
    }

    /** 切到第 idx 张，异步解码，带页码。 */
    private void showFullAt(int idx) {
        if (idx < 0 || idx >= items.size()) return;
        fullIndex = idx;
        fullCounter.setText((idx + 1) + " / " + items.size());
        fullImage.setImageDrawable(null);

        final int want = idx;
        pool.execute(() -> {
            Bitmap bmp = loadThumb(items.get(want).file, 2048);
            ui.post(() -> {
                if (fullIndex == want && bmp != null
                        && fullDialog != null && fullDialog.isShowing()) {
                    fullImage.setImageBitmap(bmp);
                }
            });
        });
    }

    private Bitmap loadThumb(File f, int maxSide) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getAbsolutePath(), bounds);
            int sample = 1;
            while (bounds.outWidth / sample > maxSide
                    || bounds.outHeight / sample > maxSide) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            return BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
        } catch (Exception e) {
            return null;
        }
    }

    // ───────────────────────── 生命周期 ─────────────────────────

    @Override
    protected void onDestroy() {
        pool.shutdownNow();
        // 缓存故意保留：回到主界面后还能从「继续查看上次拆解」进来。
        // 新的一次拆帧会清掉旧目录，不会无限堆积。
        super.onDestroy();
    }
}
