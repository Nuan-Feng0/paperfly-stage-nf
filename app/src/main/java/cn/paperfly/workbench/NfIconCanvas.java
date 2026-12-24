package cn.paperfly.workbench;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewOutlineProvider;

import java.util.ArrayList;
import java.util.List;

/** 图标编辑器画布：底下是整张应用图标，手指直接在图标上画。位图固定 256×256。 */
final class NfIconCanvas extends View {
    interface Listener { void changed(); }
    interface HistoryListener { void onHistoryChanged(boolean canUndo, boolean canRedo, boolean eraser); }

    private static final int MAX_UNDO = 16;
    private final Paint brush = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint blit = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF dst = new RectF();
    private final List<Bitmap> undo = new ArrayList<>();
    private final List<Bitmap> redo = new ArrayList<>();
    private Bitmap bitmap;
    private Canvas bitmapCanvas;
    private float lastX, lastY;
    private boolean drawing;
    private boolean eraser;
    private int brushColor = Color.WHITE;
    private Listener listener;
    private HistoryListener historyListener;

    NfIconCanvas(Context context) {
        super(context);
        brush.setStyle(Paint.Style.STROKE);
        brush.setStrokeCap(Paint.Cap.ROUND);
        brush.setStrokeJoin(Paint.Join.ROUND);
        brush.setColor(Color.WHITE);
        brush.setStrokeWidth(8f);
        border.setStyle(Paint.Style.STROKE);
        border.setStrokeWidth(Math.max(1.5f, WorkbenchUi.dp(context, 1.5f)));
        border.setColor(WorkbenchUi.ACCENT);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                int width = view.getWidth(), height = view.getHeight();
                if (width <= 0 || height <= 0) return;
                float radius = Math.min(width, height) * 0.22f;
                outline.setRoundRect(0, 0, width, height, radius);
            }
        });
        setClipToOutline(true);
    }

    void setListener(Listener listener) { this.listener = listener; }

    void setHistoryListener(HistoryListener listener) {
        this.historyListener = listener;
        notifyHistory();
    }

    /** 传进来的位图会被拷成可涂改的 ARGB_8888，固定成 256×256。 */
    void setBitmap(Bitmap source) {
        if (source == null) {
            bitmap = null; bitmapCanvas = null; undo.clear(); redo.clear();
            invalidate(); notifyHistory(); return;
        }
        Bitmap scaled = source;
        if (source.getWidth() != NfOverrides.ICON_SIZE || source.getHeight() != NfOverrides.ICON_SIZE) {
            scaled = Bitmap.createScaledBitmap(source, NfOverrides.ICON_SIZE, NfOverrides.ICON_SIZE, true);
        }
        bitmap = scaled.copy(Bitmap.Config.ARGB_8888, true);
        bitmapCanvas = new Canvas(bitmap);
        undo.clear();
        redo.clear();
        invalidate();
        if (listener != null) listener.changed();
        notifyHistory();
    }

    Bitmap bitmap() { return bitmap; }

    void setBrushColor(int color) {
        brushColor = color;
        eraser = false;
        applyBrushMode();
        notifyHistory();
    }

    void setBrushWidth(float widthPx) { brush.setStrokeWidth(widthPx); }

    void setEraser(boolean on) {
        if (eraser == on) return;
        eraser = on;
        applyBrushMode();
        notifyHistory();
    }

    boolean isEraser() { return eraser; }

    private void applyBrushMode() {
        if (eraser) {
            brush.setColor(Color.TRANSPARENT);
            brush.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
        } else {
            brush.setColor(brushColor);
            brush.setXfermode(null);
        }
    }

    boolean canUndo() { return !undo.isEmpty(); }
    boolean canRedo() { return !redo.isEmpty(); }

    void undo() {
        if (undo.isEmpty() || bitmap == null) return;
        redo.add(bitmap.copy(Bitmap.Config.ARGB_8888, true));
        Bitmap restored = undo.remove(undo.size() - 1);
        install(restored);
        notifyHistory();
    }

    void redo() {
        if (redo.isEmpty() || bitmap == null) return;
        undo.add(bitmap.copy(Bitmap.Config.ARGB_8888, true));
        Bitmap restored = redo.remove(redo.size() - 1);
        install(restored);
        notifyHistory();
    }

    private void install(Bitmap source) {
        bitmap = source.copy(Bitmap.Config.ARGB_8888, true);
        bitmapCanvas = new Canvas(bitmap);
        invalidate();
        if (listener != null) listener.changed();
    }

    private void pushUndo() {
        if (bitmap == null) return;
        undo.add(bitmap.copy(Bitmap.Config.ARGB_8888, true));
        while (undo.size() > MAX_UNDO) undo.remove(0);
        redo.clear();
        notifyHistory();
    }

    private void notifyHistory() {
        if (historyListener != null) historyListener.onHistoryChanged(canUndo(), canRedo(), eraser);
    }

    @Override protected void onDraw(Canvas canvas) {
        int width = getWidth(), height = getHeight();
        int side = Math.min(width, height);
        float left = (width - side) / 2f, top = (height - side) / 2f;
        dst.set(left, top, left + side, top + side);
        if (bitmap != null) canvas.drawBitmap(bitmap, null, dst, blit);
        // 画图边界线：贴着图片四边画一圈圆角线，方便看清哪些地方能画、边界在哪里。
        float inset = border.getStrokeWidth() * 0.5f;
        float radius = Math.max(0f, side * 0.22f - inset);
        RectF line = new RectF(dst.left + inset, dst.top + inset, dst.right - inset, dst.bottom - inset);
        canvas.drawRoundRect(line, radius, radius, border);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (bitmap == null) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                pushUndo();
                drawing = true;
                lastX = mapX(event.getX());
                lastY = mapY(event.getY());
                drawDot(lastX, lastY);
                invalidate();
                if (listener != null) listener.changed();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (!drawing) return true;
                float x = mapX(event.getX()), y = mapY(event.getY());
                if (bitmapCanvas != null) bitmapCanvas.drawLine(lastX, lastY, x, y, brush);
                lastX = x;
                lastY = y;
                invalidate();
                if (listener != null) listener.changed();
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                drawing = false;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    private void drawDot(float x, float y) {
        Paint dot = new Paint(brush);
        dot.setStyle(Paint.Style.FILL);
        if (bitmapCanvas != null) bitmapCanvas.drawCircle(x, y, brush.getStrokeWidth() / 2f, dot);
    }

    private float mapX(float viewX) {
        if (dst.width() <= 0) return 0;
        return (viewX - dst.left) * bitmap.getWidth() / dst.width();
    }

    private float mapY(float viewY) {
        if (dst.height() <= 0) return 0;
        return (viewY - dst.top) * bitmap.getHeight() / dst.height();
    }
}