package wtf.mahdi.glassesconnect.ui.companion;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Shader;

import androidx.core.graphics.PathParser;

import java.util.HashMap;

/** Coordinates are local to one half of soul_scene_0. Created on a worker, drawn on the UI thread. */
final class AndroidWindowPuppet extends WindowPuppet {
    private final Bitmap plate = Bitmap.createBitmap(887, 887, Bitmap.Config.ARGB_8888);
    private final Bitmap whale;
    private final BitmapShader source;
    private final Matrix offset = new Matrix();
    private final HashMap<String, Path> paths = new HashMap<>();
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Rect board = new Rect(0,0,887,887);
    private final Rect toyBounds = new Rect(305,370,553,618);
    private final Path pen = new Path();
    private final WindowMotion pose = new WindowMotion();
    private Canvas canvas;

    AndroidWindowPuppet(Bitmap sheet, Bitmap whale, boolean night) {
        super(night);
        this.whale = whale;
        source = new BitmapShader(sheet, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        offset.setTranslate(night ? -887 : 0,0);
        source.setLocalMatrix(offset);
        ink.setStrokeCap(Paint.Cap.ROUND);
        canvas = new Canvas(plate);
        paintBack();
        canvas = null;
        int[] pixels = new int[887*887];
        plate.getPixels(pixels,0,887,0,0,887,887);
        padJoints(pixels);
        plate.setPixels(pixels,0,887,0,0,887,887);
        plate.prepareToDraw();
    }

    void render(Canvas target, float width, float height, double seconds, double age,
            boolean sleepy, boolean cheerful, boolean feast) {
        if (width <= 0 || height <= 0) return;
        canvas = target;
        int checkpoint = target.save();
        try {
            target.clipRect(0, 0, width, height);
            float scale = Math.max(width, height) / 883f;
            target.translate((width - scale * 887f) / 2, (height - scale * 887f) / 2);
            target.scale(scale, scale);
            pose.sample(seconds,night,sleepy,cheerful,age,feast);
            drawPose(pose, seconds, age);
        } finally {
            target.restoreToCount(checkpoint);
            canvas = null;
        }
    }

    private Path path(String data) {
        Path result = paths.get(data);
        if (result == null) {
            result = PathParser.createPathFromPathData(data);
            paths.put(data,result);
        }
        return result;
    }

    @Override void push() { canvas.save(); }
    @Override void pop() { canvas.restore(); }
    @Override void joint(float angle, float x, float y) { canvas.rotate(angle, x, y); }
    @Override void move(float x, float y) { canvas.translate(x,y); }
    @Override void backdrop() { ink.setAlpha(255); canvas.drawBitmap(plate,null,board,ink); }
    @Override void toy() { ink.setAlpha(255); canvas.drawBitmap(whale,null,toyBounds,ink); }
    @Override void reveal(float x,float y,float w,float h) { canvas.clipRect(x,y,x+w,y+h); }

    @Override void texture(String data,float dx,float dy) {
        ink.setStyle(Paint.Style.FILL);
        ink.setColor(0xffffffff);
        if (dx != 0 || dy != 0) {
            canvas.save();
            canvas.clipPath(path(data));
            canvas.translate(-dx,-dy);
        }
        ink.setShader(source);
        canvas.drawPath(path(data),ink);
        ink.setShader(null);
        if (dx != 0 || dy != 0) canvas.restore();
    }

    @Override void flat(String data,int color) {
        ink.setStyle(Paint.Style.FILL);
        ink.setColor(color);
        ink.setAntiAlias(color != MATTE);
        canvas.drawPath(path(data),ink);
        ink.setAntiAlias(true);
    }

    @Override void oval(float x,float y,float rx,float ry,int color) {
        ink.setStyle(Paint.Style.FILL);
        ink.setColor(color);
        canvas.drawOval(x-rx,y-ry,x+rx,y+ry,ink);
    }

    @Override void curve(int color,float w,float x,float y,float a,float b,float c,float d,float e,float f) {
        ink.setStyle(w == 0 ? Paint.Style.FILL : Paint.Style.STROKE);
        ink.setColor(color);
        ink.setStrokeWidth(w);
        pen.rewind();
        pen.moveTo(x,y);
        pen.cubicTo(a,b,c,d,e,f);
        canvas.drawPath(pen,ink);
    }
}
