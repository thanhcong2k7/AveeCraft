package com.daaw.avee.comp.Visualizer.Graphic;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import com.daaw.avee.Common.Utils;
import com.daaw.avee.Common.Vec2f;
import com.daaw.avee.Common.Vec2i;
import com.daaw.avee.Common.tlog;
import java.text.Normalizer;
import java.util.HashMap;
import mdesl.graphics.ITexture;

/* loaded from: classes.dex */
public class SpriteFont {
    private static final int MAX_ATLAS_DIM = 4096;
    private static final int PAD = 8;

    private AtlasTexture atlasTexture;
    private CharSet charSet;
    private int fontMetricHeight;
    private int fontMetricMaxHeight;
    private Glyph[] glyphs;
    private final Glyph[] asciiGlyphs = new Glyph[128];
    private final HashMap<Integer, Glyph> unicodeGlyphs = new HashMap<>();

    private VTexture texture;
    private Vec2f textureDim;
    private boolean valid;

    private Paint atlasPaint;
    private Bitmap atlasBitmap;
    private Canvas atlasCanvas;
    private int atlasW;
    private int atlasH;
    private int ascent;
    private int descent;
    private int packX;
    private int packTopY;
    private int currentRowMaxH;
    private int postAsciiPackX;
    private int postAsciiPackTopY;
    private int postAsciiRowMaxH;
    private boolean hasDynamicAtlas;

    public static String normalizeText(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        int len = s.length();
        for (int i = 0; i < len; i++) {
            if (s.charAt(i) >= 128) {
                return Normalizer.normalize(s, Normalizer.Form.NFC);
            }
        }
        return s;
    }

    public SpriteFont(Typeface typeface, int i, CharSet charSet) {
        this.valid = true;
        this.charSet = charSet;
        try {
            init(typeface, i);
        } catch (Exception e) {
            tlog.e(e, "failed to create SpriteFont");
            this.valid = false;
        }
        if (isValid()) {
            return;
        }
        try {
            init(typeface, Math.max(8, i / 2));
        } catch (Exception e2) {
            tlog.e(e2, "failed to create SpriteFont");
            this.valid = false;
        }
        if (isValid()) {
            return;
        }
        tlog.w("failed to create SpriteFont");
    }

    public SpriteFont(String str, int i, Rect[] rectArr, CharSet charSet) {
        this.valid = true;
        this.charSet = charSet;
        this.fontMetricHeight = i;
        this.fontMetricMaxHeight = i;
        this.glyphs = new Glyph[charSet.count()];
        for (int i2 = 0; i2 < this.charSet.count(); i2++) {
            Glyph g = new Glyph();
            g.x = rectArr[i2].left;
            g.y = rectArr[i2].top;
            g.width = rectArr[i2].width();
            float f = i;
            g.height = f;
            g.spaceWidth = rectArr[i2].width();
            g.spaceHeight = f;
            this.glyphs[i2] = g;
            char ch = this.charSet.getCharByIndex(i2);
            if (ch < 128) {
                this.asciiGlyphs[ch] = g;
            }
        }
        this.texture = new VTexture(str, 9729, 9729, 10497, false);
        this.atlasTexture = new AtlasTexture(this.texture, true);
        this.textureDim = new Vec2f(this.texture.getWidth(), this.texture.getHeight());
    }

    private void init(Typeface typeface, int sizePx) {
        this.valid = true;
        this.unicodeGlyphs.clear();
        for (int idx = 0; idx < this.asciiGlyphs.length; idx++) {
            this.asciiGlyphs[idx] = null;
        }

        Paint paint = new Paint();
        paint.setTypeface(typeface != null ? typeface : Typeface.DEFAULT);
        paint.setTextSize(Math.max(1, sizePx));
        paint.setAntiAlias(true);
        paint.setColor(-1);
        paint.setTextAlign(Paint.Align.LEFT);
        this.atlasPaint = paint;

        Paint.FontMetricsInt fm = paint.getFontMetricsInt();
        this.fontMetricMaxHeight = Math.max(1, fm.bottom - fm.top);
        this.fontMetricHeight = Math.max(1, fm.descent - fm.ascent);
        this.ascent = Math.max(1, Math.abs(fm.top));
        this.descent = Math.max(0, Math.abs(fm.bottom));

        int count = this.charSet.count();
        this.glyphs = new Glyph[count];

        int estGrid = (int) Math.ceil(Math.sqrt(Math.max(1, count)));
        int initEst = estGrid * (this.fontMetricMaxHeight + PAD * 2);
        int maxWidth = Math.max(128, pow2roundup(initEst));
        int rowStep = Math.max(this.fontMetricMaxHeight, this.ascent + this.descent) + PAD;

        Rect[] glyphBounds = new Rect[count];
        float[] widths = new float[count];
        char[] chars = new char[count];
        for (int idx = 0; idx < count; idx++) {
            chars[idx] = this.charSet.getCharByIndex(idx);
        }
        if (paint.getTextWidths(chars, 0, count, widths) < count) {
            tlog.w("widthsReturned < charWidths.length");
        }

        int simX = PAD;
        int simTopY = PAD;
        int simRowMaxH = rowStep - PAD;
        int maxUsedX = PAD;
        boolean wrapped = false;
        for (int idx = 0; idx < count; idx++) {
            char[] ch = new char[]{chars[idx]};
            Rect r = new Rect();
            paint.getTextBounds(ch, 0, 1, r);
            glyphBounds[idx] = r;
            int gw = Math.max(0, r.width());
            int cellW = gw > 0 ? (gw + 2) : 0;
            int gAsc = Math.max(this.ascent, -r.top + 1);
            int gDesc = Math.max(this.descent, r.bottom + 1);
            int gh = Math.max(this.fontMetricMaxHeight, gAsc + gDesc);
            if (simX > PAD && simX + cellW + PAD > maxWidth) {
                simTopY += simRowMaxH + PAD;
                simX = PAD;
                simRowMaxH = 0;
                wrapped = true;
            }
            simRowMaxH = Math.max(simRowMaxH, gh);
            maxUsedX = Math.max(maxUsedX, simX + cellW + PAD);
            simX += cellW + PAD;
        }

        this.atlasW = pow2roundup(wrapped ? maxWidth : maxUsedX);
        this.atlasH = pow2roundup(simTopY + simRowMaxH + PAD + 1);

        Bitmap bmp = null;
        try {
            tlog.w("Creating bitmap atlas for fonts, W:" + this.atlasW + " H: " + this.atlasH);
            bmp = Bitmap.createBitmap(this.atlasW, this.atlasH, Bitmap.Config.ARGB_8888);
        } catch (Exception e) {
            e.printStackTrace();
        } catch (OutOfMemoryError e2) {
            e2.printStackTrace();
        }
        if (bmp == null) {
            this.valid = false;
            tlog.w("failed to create bitmap W:" + this.atlasW + " H: " + this.atlasH);
            return;
        }

        this.atlasBitmap = bmp;
        this.atlasCanvas = new Canvas(this.atlasBitmap);
        this.atlasCanvas.drawColor(0);
        this.packX = PAD;
        this.packTopY = PAD;
        this.currentRowMaxH = 0;

        for (int idx = 0; idx < count; idx++) {
            char ch = chars[idx];
            Glyph g = packGlyph(new String(new char[]{ch}), widths[idx], glyphBounds[idx]);
            this.glyphs[idx] = g;
            if (ch < 128) {
                this.asciiGlyphs[ch] = g;
            } else {
                this.unicodeGlyphs.put((int) ch, g);
            }
        }

        this.postAsciiPackX = this.packX;
        this.postAsciiPackTopY = this.packTopY;
        this.postAsciiRowMaxH = this.currentRowMaxH;
        this.hasDynamicAtlas = true;

        uploadAtlasTexture();
    }

    private Glyph packGlyph(String gs, float advanceWidth, Rect bounds) {
        int gw = Math.max(0, bounds.width());
        int hPad = gw > 0 ? 1 : 0;
        int cellW = gw + hPad * 2;

        int gAscent = Math.max(this.ascent, -bounds.top + 1);
        int gDescent = Math.max(this.descent, bounds.bottom + 1);
        int gh = Math.max(this.fontMetricMaxHeight, gAscent + gDescent);

        if (this.packX > PAD && this.packX + cellW + PAD > this.atlasW) {
            this.packTopY += Math.max(this.fontMetricMaxHeight, this.currentRowMaxH) + PAD;
            this.packX = PAD;
            this.currentRowMaxH = 0;
        }

        if (this.packTopY + gh + PAD > this.atlasH) {
            growAtlasToFit(this.packX + cellW + PAD, this.packTopY + gh + PAD);
            if (this.packX > PAD && this.packX + cellW + PAD > this.atlasW) {
                this.packTopY += Math.max(this.fontMetricMaxHeight, this.currentRowMaxH) + PAD;
                this.packX = PAD;
                this.currentRowMaxH = 0;
            }
        }

        int drawX = this.packX + hPad - bounds.left;
        int baselineY = this.packTopY + gAscent;
        if (cellW > 0) {
            this.atlasCanvas.drawText(gs, drawX, baselineY, this.atlasPaint);
        }

        Glyph g = new Glyph();
        g.x = this.packX;
        g.y = this.packTopY;
        g.width = cellW;
        g.height = gh;
        g.visualXOffset = bounds.left - hPad;
        g.visualYOffset = gDescent;
        g.spaceWidth = advanceWidth;
        g.spaceHeight = this.fontMetricHeight;

        this.currentRowMaxH = Math.max(this.currentRowMaxH, gh);
        this.packX += cellW + PAD;
        return g;
    }

    private void growAtlasToFit(int minW, int minH) {
        int targetW = Math.max(this.atlasW, pow2roundup(minW));
        int targetH = Math.max(this.atlasH, pow2roundup(minH));
        if (targetW > MAX_ATLAS_DIM) targetW = MAX_ATLAS_DIM;
        if (targetH > MAX_ATLAS_DIM) targetH = MAX_ATLAS_DIM;

        if (targetW > this.atlasW || targetH > this.atlasH) {
            try {
                Bitmap grown = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(grown);
                c.drawColor(0);
                if (this.atlasBitmap != null) {
                    c.drawBitmap(this.atlasBitmap, 0.0f, 0.0f, null);
                    this.atlasBitmap.recycle();
                }
                this.atlasBitmap = grown;
                this.atlasCanvas = c;
                this.atlasW = targetW;
                this.atlasH = targetH;
                return;
            } catch (OutOfMemoryError ignored) {
            }
        }

        // Atlas reached max size (4096x4096): clear dynamic Unicode glyphs and reuse area after ASCII
        if (this.atlasBitmap != null && this.hasDynamicAtlas) {
            this.unicodeGlyphs.clear();
            this.atlasCanvas.drawColor(0);
            this.packX = PAD;
            this.packTopY = PAD;
            this.currentRowMaxH = 0;
            int count = this.charSet != null ? this.charSet.count() : 0;
            for (int idx = 0; idx < count; idx++) {
                char ch = this.charSet.getCharByIndex(idx);
                String gs = String.valueOf(ch);
                Rect r = new Rect();
                this.atlasPaint.getTextBounds(gs, 0, 1, r);
                float adv = this.atlasPaint.measureText(gs);
                Glyph g = packGlyph(gs, adv, r);
                this.glyphs[idx] = g;
                if (ch < 128) {
                    this.asciiGlyphs[ch] = g;
                }
            }
            this.postAsciiPackX = this.packX;
            this.postAsciiPackTopY = this.packTopY;
            this.postAsciiRowMaxH = this.currentRowMaxH;
        }
    }

    private void uploadAtlasTexture() {
        if (this.atlasTexture != null) {
            this.atlasTexture.dispose();
            this.atlasTexture = null;
            this.texture = null;
        }
        this.textureDim = new Vec2f(this.atlasW, this.atlasH);
        this.texture = new VTexture(this.atlasBitmap, 9729, 9729, 33071, false);
        this.atlasTexture = new AtlasTexture(this.texture, true);
    }

    public void ensureGlyphsForText(String text) {
        if (!this.valid || !this.hasDynamicAtlas || text == null || text.isEmpty()) {
            return;
        }
        String norm = normalizeText(text);
        boolean dirty = false;
        int len = norm.length();
        for (int i = 0; i < len; ) {
            int cp = norm.codePointAt(i);
            int cc = Character.charCount(cp);
            i += cc;
            if (cp < 32) {
                continue;
            }
            if (cp < 128 && this.asciiGlyphs[cp] != null) {
                continue;
            }
            if (this.unicodeGlyphs.containsKey(cp)) {
                continue;
            }
            String gs = new String(Character.toChars(cp));
            Rect r = new Rect();
            this.atlasPaint.getTextBounds(gs, 0, gs.length(), r);
            float adv = this.atlasPaint.measureText(gs);
            Glyph g = packGlyph(gs, adv, r);
            if (cp < 128) {
                this.asciiGlyphs[cp] = g;
            } else {
                this.unicodeGlyphs.put(cp, g);
            }
            dirty = true;
        }
        if (dirty) {
            uploadAtlasTexture();
        }
    }

    public boolean isValid() {
        return this.valid;
    }

    static int pow2roundup(int i) {
        return Utils.pow2roundup(i, MAX_ATLAS_DIM);
    }

    public Vec2f textureDim() {
        return this.textureDim;
    }

    public float fontHeight() {
        return this.fontMetricHeight;
    }

    public float fontMaxHeight() {
        return this.fontMetricMaxHeight;
    }

    public void dispose() {
        if (this.atlasTexture != null) {
            this.atlasTexture.dispose();
            this.atlasTexture = null;
        }
        this.texture = null;
        if (this.atlasBitmap != null) {
            this.atlasBitmap.recycle();
            this.atlasBitmap = null;
        }
        this.atlasCanvas = null;
    }

    public Glyph getSpriteDescByCodePoint(int cp) {
        if (cp >= 0 && cp < 128) {
            Glyph g = this.asciiGlyphs[cp];
            if (g != null) return g;
        } else {
            Glyph g = this.unicodeGlyphs.get(cp);
            if (g != null) return g;
        }
        if (this.asciiGlyphs[' '] != null) {
            return this.asciiGlyphs[' '];
        }
        if (this.glyphs != null && this.glyphs.length > 0 && this.glyphs[0] != null) {
            return this.glyphs[0];
        }
        return new Glyph();
    }

    public Glyph getSpriteDescByChar(char c) {
        if (c < 128 && this.asciiGlyphs[c] != null) {
            return this.asciiGlyphs[c];
        }
        if (this.unicodeGlyphs.containsKey((int) c)) {
            return this.unicodeGlyphs.get((int) c);
        }
        return this.glyphs[this.charSet.getIndexByChar(c)];
    }

    public ITexture getTexture() {
        return this.texture;
    }

    public IAtlasTexture getEntryTexture() {
        return this.atlasTexture;
    }

    public Vec2i measureText(String str) {
        if (str == null || str.isEmpty()) {
            return new Vec2i(0, (int) fontHeight());
        }
        String norm = normalizeText(str);
        float f = 0.0f;
        for (int i = 0; i < norm.length(); ) {
            int cp = norm.codePointAt(i);
            f += getSpriteDescByCodePoint(cp).width;
            i += Character.charCount(cp);
        }
        return new Vec2i((int) f, (int) fontHeight());
    }

    public int measureTextY() {
        return (int) fontHeight();
    }

    /* loaded from: classes.dex */
    public class Glyph {
        public float height;
        public float spaceHeight;
        public float spaceWidth;
        public float visualXOffset;
        public float visualYOffset;
        public float width;
        public float x;
        public float y;

        public Glyph() {
        }
    }
}
