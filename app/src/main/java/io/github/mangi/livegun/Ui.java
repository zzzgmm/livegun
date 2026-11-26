package io.github.mangi.livegun;

import android.os.Build;
import android.view.View;
import android.view.WindowInsets;

/**
 * Android 15+ 强制 edge-to-edge，内容会钻到状态栏底下。
 * 这里统一给根视图补上系统栏的内边距。
 */
public final class Ui {

    private Ui() {
    }

    public static void applyInsets(View root) {
        if (root == null) return;
        final int l = root.getPaddingLeft();
        final int t = root.getPaddingTop();
        final int r = root.getPaddingRight();
        final int b = root.getPaddingBottom();

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top;
            int bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars()
                                | WindowInsets.Type.displayCutout());
                top = bars.top;
                bottom = bars.bottom;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(l, t + top, r, b + bottom);
            return insets;
        });
        root.requestApplyInsets();
    }
}
