package io.github.mangi.livegun;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Size;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 扫描结果列表：把相册里所有真正的 Live 图铺出来，自己挑要拆哪些。
 */
public class LivePickerActivity extends Activity {

    /** 扫描结果缓存，MainActivity 扫描完填这里，两边共用。 */
    public static final List<Uri> CACHED_URIS = new ArrayList<>();
    public static final List<String> CACHED_NAMES = new ArrayList<>();

    private final List<Uri> uris = new ArrayList<>();
    private final List<String> names = new ArrayList<>();

    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final java.util.Set<Integer> picks = new java.util.HashSet<>();

    private TextView tvTitle;
    private TextView tvCount;
    private Button btnAll;
    private Button btnGo;
    private GridView grid;
    private ThumbAdapter adapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_live_picker);
        Ui.applyInsets(findViewById(android.R.id.content));

        uris.addAll(CACHED_URIS);
        names.addAll(CACHED_NAMES);

        tvTitle = findViewById(R.id.tv_pick_title);
        tvCount = findViewById(R.id.tv_pick_count);
        btnAll = findViewById(R.id.btn_pick_all);
        btnGo = findViewById(R.id.btn_pick_go);
        grid = findViewById(R.id.pick_grid);

        tvTitle.setText("相册里的 Live 图 · " + uris.size() + " 个");

        adapter = new ThumbAdapter();
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((parent, view, position, id) -> toggle(position));

        findViewById(R.id.btn_pick_back).setOnClickListener(v -> {
            setResult(RESULT_CANCELED);
            finish();
        });
        btnAll.setOnClickListener(v -> toggleAll());
        btnGo.setOnClickListener(v -> confirm());

        updateLabel();
    }

    private void toggle(int pos) {
        if (pos < 0 || pos >= uris.size()) return;
        if (!picks.remove(pos)) picks.add(pos);
        adapter.notifyDataSetChanged();
        updateLabel();
    }

    private void toggleAll() {
        boolean allSelected = picks.size() == uris.size();
        picks.clear();
        if (!allSelected) {
            for (int i = 0; i < uris.size(); i++) picks.add(i);
        }
        btnAll.setText(allSelected ? "全选" : "全不选");
        adapter.notifyDataSetChanged();
        updateLabel();
    }

    private void updateLabel() {
        int n = picks.size();
        tvCount.setText(n == 0 ? "未选择" : "已选 " + n + " / " + uris.size() + " 个");
        btnGo.setEnabled(n > 0);
        btnGo.setText(n == 0 ? "开始拆帧" : "拆选中的 " + n + " 个");
    }

    private void confirm() {
        if (picks.isEmpty()) {
            Toast.makeText(this, "先勾选要拆的 Live 图", Toast.LENGTH_SHORT).show();
            return;
        }
        ArrayList<Integer> sorted = new ArrayList<>(picks);
        java.util.Collections.sort(sorted);

        ArrayList<String> outUris = new ArrayList<>();
        ArrayList<String> outNames = new ArrayList<>();
        for (int idx : sorted) {
            outUris.add(uris.get(idx).toString());
            outNames.add(names.get(idx));
        }
        Intent data = new Intent();
        data.putStringArrayListExtra("uris", outUris);
        data.putStringArrayListExtra("names", outNames);
        setResult(RESULT_OK, data);
        finish();
    }

    // ───────────────────────── 网格 ─────────────────────────

    private class ThumbAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return uris.size();
        }

        @Override
        public Object getItem(int position) {
            return uris.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View v = convertView;
            if (v == null) {
                v = getLayoutInflater().inflate(R.layout.item_live, parent, false);
            }
            ImageView img = v.findViewById(R.id.item_img);
            TextView name = v.findViewById(R.id.item_name);
            TextView check = v.findViewById(R.id.item_check);

            boolean on = picks.contains(position);
            check.setVisibility(on ? View.VISIBLE : View.GONE);
            img.setAlpha(1f);           // 同上，选中状态只靠勾选标记区分
            name.setText(names.get(position));

            final ImageView target = img;
            final int want = position;
            target.setTag(want);
            target.setImageDrawable(null);
            target.setBackgroundColor(0xFFE5E7EB);

            final Uri u = uris.get(position);
            pool.execute(() -> {
                Bitmap bmp = loadThumb(u);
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

    private Bitmap loadThumb(Uri u) {
        try {
            return getContentResolver().loadThumbnail(u, new Size(360, 360), null);
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    protected void onDestroy() {
        pool.shutdownNow();
        super.onDestroy();
    }
}
