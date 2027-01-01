package app.pora;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Small view helpers shared by the setup and departures screens. */
final class Ui {
    static final int PAPER = 0xFFFFFFFF, INK = 0xFF10223B, SOFT = 0xFF4B617B;
    static final int BLUE = 0xFF1659D8, TINT = 0xFFEAF2FF, CLOUD = 0xFFF3F6FB;
    static final int LINE = 0xFFE0E7F1, GREEN = 0xFF006B59, AMBER = 0xFF94520B;
    static final int MATCH = -1, WRAP = -2;
    static final int BACK = 1, SEARCH = 2, NEXT = 3, REFRESH = 4, PIN = 5, CLOSE = 6,
            CHECK = 7, ALERT = 8, CLOCK = 9, EDIT = 10, LOCATION = 11;
    final Activity context;
    private final float density;

    Ui(Activity context) {
        this.context = context;
        density = context.getResources().getDisplayMetrics().density;
    }

    int dp(int n) { return Math.round(n * density); }

    @SuppressWarnings("deprecation")
    LinearLayout install() {
        Window w = context.getWindow();
        w.setStatusBarColor(0x00000000);
        w.setNavigationBarColor(PAPER);
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        LinearLayout outer = col();
        outer.setBackgroundColor(PAPER);
        outer.setGravity(Gravity.CENTER_HORIZONTAL);
        outer.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        LinearLayout root = col();
        root.setFocusableInTouchMode(true);
        int width = context.getResources().getConfiguration().screenWidthDp;
        outer.addView(root, new LinearLayout.LayoutParams(width > 628 ? dp(600) : MATCH, MATCH));
        context.setContentView(outer);
        outer.requestApplyInsets();
        return root;
    }

    LinearLayout col() {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    LinearLayout row() {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    void pad(View v, int left, int top, int right, int bottom) {
        v.setPaddingRelative(dp(left), dp(top), dp(right), dp(bottom));
    }

    void add(LinearLayout parent, View child, int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(MATCH, WRAP);
        p.topMargin = dp(top);
        parent.addView(child, p);
    }

    void grow(LinearLayout parent, View child) {
        boolean vertical = parent.getOrientation() == LinearLayout.VERTICAL;
        parent.addView(child, new LinearLayout.LayoutParams(vertical ? MATCH : 0,
                vertical ? 0 : WRAP, 1));
    }

    void gap(LinearLayout parent, int size) {
        parent.addView(new View(context), dp(size), dp(size));
    }

    LinearLayout scroll(LinearLayout root) {
        ScrollView sv = new ScrollView(context);
        sv.setVerticalScrollBarEnabled(false);
        sv.setFillViewport(true);
        LinearLayout body = col();
        pad(body, 20, 6, 20, 24);
        sv.addView(body, MATCH, WRAP);
        grow(root, sv);
        return body;
    }

    TextView text(String value, int sp, int color, boolean bold) {
        TextView t = new TextView(context);
        t.setText(value);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTypeface(Typeface.create("sans-serif", bold ? Typeface.BOLD : Typeface.NORMAL));
        t.setIncludeFontPadding(false);
        t.setLineSpacing(0, 1.07f);
        return t;
    }

    GradientDrawable shape(int color, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radius));
        return g;
    }

    void tap(View v, int color, int radius, Runnable action) {
        int touch = color == BLUE ? 0x38FFFFFF : 0x201659D8;
        v.setBackground(new RippleDrawable(ColorStateList.valueOf(touch), shape(color, radius),
                shape(PAPER, radius)));
        v.setFocusable(true);
        v.setOnClickListener(clicked -> action.run());
    }

    LinearLayout button(String title, boolean primary, int symbol, Runnable action) {
        LinearLayout b = row();
        b.setGravity(Gravity.CENTER);
        b.setMinimumHeight(dp(52));
        pad(b, 12, 12, 12, 12);
        int fg = primary ? PAPER : BLUE;
        if (symbol > 0) {
            icon(b, symbol, fg, 20);
            gap(b, 9);
        }
        TextView label = text(title, 16, fg, true);
        label.setGravity(Gravity.CENTER);
        b.addView(label, WRAP, WRAP);
        tap(b, primary ? BLUE : TINT, 16, action);
        return b;
    }

    View smallButton(int glyph, String label, Runnable action) {
        View v = new Symbol(glyph, BLUE);
        v.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        v.setMinimumHeight(dp(48));
        v.setMinimumWidth(dp(48));
        v.setContentDescription(label);
        tap(v, 0x00000000, 24, action);
        return v;
    }

    void icon(LinearLayout row, int glyph, int color, int size) {
        row.addView(new Symbol(glyph, color), dp(size), dp(size));
    }

    void header(LinearLayout root, String contextLabel, Runnable back) {
        LinearLayout bar = row();
        pad(bar, back == null ? 20 : 6, 8, 20, 8);
        bar.setMinimumHeight(dp(66));
        if (back == null) {
            ImageView image = new ImageView(context);
            image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            image.setImageResource(R.drawable.bus);
            image.setBackground(shape(BLUE, 11));
            image.setClipToOutline(true);
            bar.addView(image, dp(36), dp(36));
            gap(bar, 10);
        } else {
            bar.addView(smallButton(BACK, "Назад", back), dp(48), dp(48));
        }
        grow(bar, text("Пора", 21, INK, true));
        if (!contextLabel.isEmpty()) bar.addView(text(contextLabel, 14, SOFT, false));
        add(root, bar, 0);
    }

    TextView badge(String number) {
        TextView b = text(number, 17, PAPER, true);
        pad(b, 10, 5, 10, 5);
        b.setGravity(Gravity.CENTER);
        b.setMinWidth(dp(47));
        b.setBackground(shape(BLUE, 10));
        return b;
    }

    private final class Symbol extends View {
        final int kind;
        final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Path path = new Path();

        Symbol(int kind, int color) {
            super(context);
            this.kind = kind;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            pen.setColor(color);
            pen.setStyle(Paint.Style.STROKE);
            pen.setStrokeWidth(1.95f);
            pen.setStrokeCap(Paint.Cap.ROUND);
            pen.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override protected void onDraw(Canvas c) {
            float s = Math.min(dp(24), Math.min(getWidth(), getHeight())) / 24f;
            c.save();
            c.translate((getWidth() - 24 * s) / 2f, (getHeight() - 24 * s) / 2f);
            c.scale(s, s);
            path.rewind();
            switch (kind) {
                case BACK:
                    c.drawLine(4, 12, 20, 12, pen);
                    path.moveTo(11, 5); path.lineTo(4, 12); path.lineTo(11, 19);
                    break;
                case SEARCH:
                    c.drawCircle(10, 10, 7, pen);
                    c.drawLine(15, 15, 21, 21, pen);
                    break;
                case NEXT:
                    path.moveTo(9, 6); path.lineTo(15, 12); path.lineTo(9, 18);
                    break;
                case REFRESH:
                    c.drawArc(4, 4, 20, 20, 17, 295, false, pen);
                    path.moveTo(19, 3); path.lineTo(19, 8); path.lineTo(14, 8);
                    break;
                case PIN:
                    path.moveTo(12, 22); path.cubicTo(9, 18, 5, 14, 5, 9);
                    path.cubicTo(5, 0, 19, 0, 19, 9); path.cubicTo(19, 14, 15, 18, 12, 22);
                    c.drawCircle(12, 9.5f, 2.2f, pen);
                    break;
                case CLOSE:
                    c.drawLine(6, 6, 18, 18, pen);
                    c.drawLine(18, 6, 6, 18, pen);
                    break;
                case CHECK:
                    path.moveTo(4, 12); path.lineTo(10, 18); path.lineTo(20, 6);
                    break;
                case ALERT:
                    path.moveTo(5, 15); path.lineTo(6, 9);
                    path.cubicTo(6, 1, 18, 1, 18, 9); path.lineTo(19, 15);
                    path.lineTo(21, 17); path.lineTo(3, 17); path.close();
                    c.drawLine(10.5f, 20.5f, 13.5f, 20.5f, pen);
                    break;
                case CLOCK:
                    c.drawCircle(12, 12, 9, pen);
                    path.moveTo(12, 7); path.lineTo(12, 12); path.lineTo(15, 14);
                    break;
                case EDIT:
                    path.moveTo(4, 20); path.lineTo(5, 15); path.lineTo(16, 4);
                    path.lineTo(20, 8); path.lineTo(9, 19); path.close();
                    c.drawLine(13, 7, 17, 11, pen);
                    break;
                case LOCATION:
                    path.moveTo(3, 11); path.lineTo(21, 3); path.lineTo(13, 21);
                    path.lineTo(10, 14); path.close();
                    break;
            }
            c.drawPath(path, pen);
            c.restore();
        }
    }
}
