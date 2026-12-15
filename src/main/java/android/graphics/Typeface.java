package android.graphics;

import android.content.res.AssetManager;
import com.daaw.avee.comp.Visualizer.Graphic.UnifiedFontManager;
import java.awt.Font;
import java.io.File;
import java.io.InputStream;

public class Typeface {
    public static final int NORMAL = 0;
    public static final int BOLD = 1;
    public static final int ITALIC = 2;
    public static final int BOLD_ITALIC = 3;

    public static final Typeface DEFAULT = new Typeface(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
    public static final Typeface DEFAULT_BOLD = new Typeface(new Font(Font.SANS_SERIF, Font.BOLD, 12));
    public static final Typeface DEFAULT_ITALIC = new Typeface(new Font(Font.SANS_SERIF, Font.ITALIC, 12));
    public static final Typeface DEFAULT_BOLD_ITALIC = new Typeface(new Font(Font.SANS_SERIF, Font.BOLD | Font.ITALIC, 12));
    public static final Typeface SANS_SERIF = DEFAULT;
    public static final Typeface SERIF = new Typeface(new Font(Font.SERIF, Font.PLAIN, 12));
    public static final Typeface MONOSPACE = new Typeface(new Font(Font.MONOSPACED, Font.PLAIN, 12));

    private final Font awtFont;

    public Typeface(Font awtFont) {
        this.awtFont = (awtFont != null) ? awtFont : new Font(Font.SANS_SERIF, Font.PLAIN, 12);
    }

    public Font getAwtFont() {
        return awtFont;
    }

    public int getStyle() {
        int s = NORMAL;
        if (awtFont.isBold()) s |= BOLD;
        if (awtFont.isItalic()) s |= ITALIC;
        return s;
    }

    public boolean isBold() {
        return awtFont.isBold();
    }

    public boolean isItalic() {
        return awtFont.isItalic();
    }

    public Font resolveAwtFontForCodePoint(int codePoint, float size) {
        return UnifiedFontManager.resolveAwtFontForCodePoint(this.awtFont, codePoint, size);
    }

    public static Typeface create(Typeface family, int style) {
        int awtStyle = toAwtStyle(style);
        if (family == null) {
            return defaultFromStyle(style);
        }
        return new Typeface(family.awtFont.deriveFont(awtStyle));
    }

    public static Typeface create(String familyName, int style) {
        if (familyName == null || familyName.isEmpty()) {
            return defaultFromStyle(style);
        }
        return new Typeface(new Font(familyName, toAwtStyle(style), 12));
    }

    private static int toAwtStyle(int style) {
        int s = Font.PLAIN;
        if ((style & BOLD) != 0) s |= Font.BOLD;
        if ((style & ITALIC) != 0) s |= Font.ITALIC;
        return s;
    }

    public static Typeface createFromAsset(AssetManager mgr, String path) {
        if (mgr != null && path != null) {
            try (InputStream is = mgr.open(path)) {
                if (is != null) {
                    Font f = UnifiedFontManager.loadAwtFontFromStream(is, path, 0);
                    if (f != null) {
                        return new Typeface(f);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return DEFAULT;
    }

    public static Typeface createFromFile(File file) {
        if (file != null && file.isFile()) {
            Font f = UnifiedFontManager.loadAwtFontFromFile(file, 0);
            if (f != null) {
                return new Typeface(f);
            }
        }
        return DEFAULT;
    }

    public static Typeface defaultFromStyle(int style) {
        boolean bold = (style & BOLD) != 0;
        boolean italic = (style & ITALIC) != 0;
        if (bold && italic) return DEFAULT_BOLD_ITALIC;
        if (bold) return DEFAULT_BOLD;
        if (italic) return DEFAULT_ITALIC;
        return DEFAULT;
    }
}
