package com.daaw.avee.comp.Visualizer.Graphic;

import android.content.Context;
import android.graphics.Typeface;
import com.daaw.avee.PlayerCore;
import com.daaw.avee.comp.AlbumArt.AlbumArtCore;
import java.awt.Font;
import java.awt.GraphicsEnvironment;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.zip.Inflater;

/**
 * Unified multi-format font loader and per-codepoint fallback resolver for AveeCraft (PC).
 * Supports TTF, OTF, TTC/OTC collections (#index), WOFF 1.0, PostScript Type 1 (PFB/PFA),
 * built-in internal/logical fonts, system fonts, and style modifiers (|bold, |italic, |bold_italic).
 */
public final class UnifiedFontManager {
    private static final int MAX_CACHE_ENTRIES = 32;

    private static final Map<String, Font> FONT_CACHE = new LinkedHashMap<String, Font>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Font> eldest) {
            return size() > MAX_CACHE_ENTRIES;
        }
    };

    private static volatile boolean fallbacksLoaded = false;
    private static volatile Font fallbackLatin = null;
    private static volatile Font fallbackCjk = null;
    private static volatile String[] cachedSystemFamilies = null;

    private UnifiedFontManager() {}

    public static final class ParsedSpec {
        public final String basePath;
        public final int ttcIndex;
        public final int style; // Font.PLAIN, BOLD, ITALIC, BOLD|ITALIC

        ParsedSpec(String basePath, int ttcIndex, int style) {
            this.basePath = basePath;
            this.ttcIndex = ttcIndex;
            this.style = style;
        }
    }

    public static ParsedSpec parseFontSpec(String rawSpec) {
        String s = rawSpec != null ? rawSpec.trim() : "";
        int style = Font.PLAIN;

        int pipeIdx = s.lastIndexOf('|');
        if (pipeIdx >= 0) {
            String mod = s.substring(pipeIdx + 1).trim().toLowerCase(Locale.ROOT);
            if ("bold".equals(mod)) {
                style = Font.BOLD;
                s = s.substring(0, pipeIdx).trim();
            } else if ("italic".equals(mod)) {
                style = Font.ITALIC;
                s = s.substring(0, pipeIdx).trim();
            } else if ("bold_italic".equals(mod) || "bolditalic".equals(mod)) {
                style = Font.BOLD | Font.ITALIC;
                s = s.substring(0, pipeIdx).trim();
            } else if ("regular".equals(mod) || "plain".equals(mod) || "normal".equals(mod)) {
                style = Font.PLAIN;
                s = s.substring(0, pipeIdx).trim();
            }
        }

        if (s.startsWith("internal_")) {
            int colon = s.indexOf(':');
            if (colon > 0) {
                s = s.substring(0, colon);
            }
        }

        int ttcIndex = 0;
        int hashIdx = s.lastIndexOf('#');
        if (hashIdx > 0 && hashIdx < s.length() - 1) {
            String suffix = s.substring(hashIdx + 1).trim();
            boolean digits = !suffix.isEmpty();
            for (int i = 0; i < suffix.length(); i++) {
                if (!Character.isDigit(suffix.charAt(i))) {
                    digits = false;
                    break;
                }
            }
            if (digits) {
                try {
                    ttcIndex = Math.max(0, Integer.parseInt(suffix));
                    s = s.substring(0, hashIdx);
                } catch (NumberFormatException ignored) {
                }
            }
        }

        return new ParsedSpec(s, ttcIndex, style);
    }

    public static String applyStyleModifier(String rawSpec, int style) {
        ParsedSpec p = parseFontSpec(rawSpec);
        String base = p.basePath + (p.ttcIndex > 0 ? ("#" + p.ttcIndex) : "");
        if ("default_bold".equals(base) || "default_italic".equals(base) || "default_bold_italic".equals(base)) {
            if (style == (Font.BOLD | Font.ITALIC)) return "default_bold_italic";
            if (style == Font.BOLD) return "default_bold";
            if (style == Font.ITALIC) return "default_italic";
            return "";
        }
        if ("serif".equals(base) || "serif_bold".equals(base) || "serif_italic".equals(base) || "serif_bold_italic".equals(base)) {
            if (style == (Font.BOLD | Font.ITALIC)) return "serif_bold_italic";
            if (style == Font.BOLD) return "serif_bold";
            if (style == Font.ITALIC) return "serif_italic";
            return "serif";
        }
        if ("monospace".equals(base) || "monospace_bold".equals(base)) {
            if ((style & Font.BOLD) != 0 && (style & Font.ITALIC) != 0) return "monospace|bold_italic";
            if (style == Font.BOLD) return "monospace_bold";
            if (style == Font.ITALIC) return "monospace|italic";
            return "monospace";
        }
        if (style == (Font.BOLD | Font.ITALIC)) return base + "|bold_italic";
        if (style == Font.BOLD) return base + "|bold";
        if (style == Font.ITALIC) return base + "|italic";
        return base;
    }

    public static boolean isSupportedFontExtension(String lowerName) {
        if (lowerName == null) return false;
        int hash = lowerName.lastIndexOf('#');
        if (hash > 0) lowerName = lowerName.substring(0, hash);
        return lowerName.endsWith(".ttf")
                || lowerName.endsWith(".otf")
                || lowerName.endsWith(".ttc")
                || lowerName.endsWith(".otc")
                || lowerName.endsWith(".woff")
                || lowerName.endsWith(".pfb")
                || lowerName.endsWith(".pfa");
    }

    public static boolean isExternalFontAsset(String fontPath) {
        if (fontPath == null) return false;
        String base = parseFontSpec(fontPath).basePath;
        if (base.isEmpty() || "default".equals(base)
                || "default_bold".equals(base) || "default_italic".equals(base) || "default_bold_italic".equals(base)
                || "serif".equals(base) || "serif_bold".equals(base) || "serif_italic".equals(base) || "serif_bold_italic".equals(base)
                || "monospace".equals(base) || "monospace_bold".equals(base)
                || base.startsWith("internal_")
                || base.startsWith("system:")) {
            return false;
        }
        return true;
    }

    public static Typeface resolveTypeface(String rawFontSpec) {
        ParsedSpec parsed = parseFontSpec(rawFontSpec);
        String key = parsed.basePath;
        int style = parsed.style;

        Font resolved = null;
        if (key.isEmpty() || "default".equals(key)) {
            resolved = loadDefaultSans(style);
        } else if ("default_bold".equals(key)) {
            resolved = loadDefaultSans(style | Font.BOLD);
        } else if ("default_italic".equals(key)) {
            resolved = loadDefaultSans(style | Font.ITALIC);
        } else if ("default_bold_italic".equals(key)) {
            resolved = loadDefaultSans(Font.BOLD | Font.ITALIC);
        } else if ("serif".equals(key)) {
            resolved = new Font(Font.SERIF, style, 12);
        } else if ("serif_bold".equals(key)) {
            resolved = new Font(Font.SERIF, style | Font.BOLD, 12);
        } else if ("serif_italic".equals(key)) {
            resolved = new Font(Font.SERIF, style | Font.ITALIC, 12);
        } else if ("serif_bold_italic".equals(key)) {
            resolved = new Font(Font.SERIF, Font.BOLD | Font.ITALIC, 12);
        } else if ("monospace".equals(key)) {
            resolved = new Font(Font.MONOSPACED, style, 12);
        } else if ("monospace_bold".equals(key)) {
            resolved = new Font(Font.MONOSPACED, style | Font.BOLD, 12);
        } else if ("internal_0".equals(key)) {
            resolved = loadResourceFont("fonts/greatvibes-regular.otf", style);
        } else if ("internal_1".equals(key)) {
            resolved = loadResourceFont("fonts/notomono-regular.ttf", style);
        } else if ("internal_2".equals(key)) {
            resolved = loadResourceFont("fonts/orbitron-medium.otf", style);
        } else if ("internal_3".equals(key)) {
            resolved = loadResourceFont("fonts/orkney-light.otf", style);
        } else if ("internal_4".equals(key)) {
            resolved = loadResourceFont("fonts/fallback-latin.ttf", style);
        } else if ("internal_5".equals(key)) {
            resolved = loadResourceFont("fonts/fallback-cjk.ttf", style);
        } else if (key.startsWith("system:")) {
            String family = key.substring("system:".length()).trim();
            if (!family.isEmpty()) {
                resolved = new Font(family, style, 12);
            }
        } else {
            File fontFile = AlbumArtCore.resolveLocalOrFile(key);
            if (fontFile != null && fontFile.isFile()) {
                resolved = loadAwtFontFromFile(fontFile, parsed.ttcIndex);
                if (resolved != null && style != Font.PLAIN) {
                    resolved = resolved.deriveFont(style);
                }
            }
        }

        if (resolved == null) {
            resolved = loadDefaultSans(style);
        }
        return new Typeface(resolved);
    }

    private static Font loadDefaultSans(int style) {
        ensureFallbacksLoaded();
        if (fallbackLatin != null) {
            return style == Font.PLAIN ? fallbackLatin : fallbackLatin.deriveFont(style);
        }
        return new Font(Font.SANS_SERIF, style, 12);
    }

    private static Font loadResourceFont(String assetPath, int style) {
        String cacheKey = "res:" + assetPath + "|s=" + style;
        synchronized (FONT_CACHE) {
            Font cached = FONT_CACHE.get(cacheKey);
            if (cached != null) return cached;
        }
        Font base = null;
        Context appContext = PlayerCore.s() != null ? PlayerCore.s().getAppContext() : null;
        if (appContext != null && appContext.getAssets() != null) {
            try (InputStream is = appContext.getAssets().open(assetPath)) {
                if (is != null) {
                    base = loadAwtFontFromStream(is, assetPath, 0);
                }
            } catch (Exception ignored) {
            }
        }
        if (base == null) {
            try (InputStream is = UnifiedFontManager.class.getResourceAsStream("/" + assetPath)) {
                if (is != null) {
                    base = loadAwtFontFromStream(is, assetPath, 0);
                }
            } catch (Exception ignored) {
            }
        }
        if (base == null) {
            return null;
        }
        Font styled = (style == Font.PLAIN) ? base : base.deriveFont(style);
        synchronized (FONT_CACHE) {
            FONT_CACHE.put(cacheKey, styled);
        }
        return styled;
    }

    public static Font loadAwtFontFromFile(File file, int ttcIndex) {
        if (file == null || !file.isFile()) return null;
        String cacheKey = "file:" + file.getAbsolutePath() + "#" + ttcIndex + "@m=" + file.lastModified();
        synchronized (FONT_CACHE) {
            Font cached = FONT_CACHE.get(cacheKey);
            if (cached != null) return cached;
        }
        Font loaded = null;
        try {
            byte[] data = Files.readAllBytes(file.toPath());
            loaded = loadAwtFontFromBytes(data, file.getName(), ttcIndex);
        } catch (Exception ignored) {
        }
        if (loaded != null) {
            synchronized (FONT_CACHE) {
                FONT_CACHE.put(cacheKey, loaded);
            }
        }
        return loaded;
    }

    public static Font loadAwtFontFromStream(InputStream is, String nameHint, int ttcIndex) throws IOException {
        if (is == null) return null;
        byte[] data = is.readAllBytes();
        return loadAwtFontFromBytes(data, nameHint, ttcIndex);
    }

    public static Font loadAwtFontFromBytes(byte[] data, String nameHint, int ttcIndex) {
        if (data == null || data.length < 12) return null;
        String lower = nameHint != null ? nameHint.toLowerCase(Locale.ROOT) : "";
        try {
            // Check WOFF 1.0 magic 'wOFF' (0x774F4646)
            if (data[0] == 'w' && data[1] == 'O' && data[2] == 'F' && data[3] == 'F') {
                byte[] sfnt = decodeWoff1ToSfnt(data);
                return Font.createFont(Font.TRUETYPE_FONT, new ByteArrayInputStream(sfnt));
            }

            // Check PostScript Type 1 (.pfb / .pfa)
            if (lower.endsWith(".pfb") || lower.endsWith(".pfa")
                    || ((data[0] & 0xFF) == 0x80 && (data[1] & 0xFF) == 0x01)
                    || (data[0] == '%' && data[1] == '!')) {
                return Font.createFont(Font.TYPE1_FONT, new ByteArrayInputStream(data));
            }

            // Check TrueType Collection 'ttcf'
            if (data[0] == 't' && data[1] == 't' && data[2] == 'c' && data[3] == 'f') {
                Font[] faces = Font.createFonts(new ByteArrayInputStream(data));
                if (faces != null && faces.length > 0) {
                    int idx = Math.max(0, Math.min(faces.length - 1, ttcIndex));
                    return faces[idx];
                }
            }

            return Font.createFont(Font.TRUETYPE_FONT, new ByteArrayInputStream(data));
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Decodes a WOFF 1.0 font container into a standard SFNT (TTF/OTF) byte array.
     */
    public static byte[] decodeWoff1ToSfnt(byte[] woff) throws IOException {
        if (woff == null || woff.length < 44) {
            throw new IOException("Truncated WOFF header");
        }
        ByteBuffer in = ByteBuffer.wrap(woff).order(ByteOrder.BIG_ENDIAN);
        int signature = in.getInt();
        if (signature != 0x774F4646) {
            throw new IOException("Invalid WOFF1 signature");
        }
        int flavor = in.getInt();
        in.getInt(); // total length
        int numTables = in.getShort() & 0xFFFF;
        in.getShort(); // reserved
        in.getInt(); // totalSfntSize
        in.position(44);

        if (numTables <= 0 || woff.length < 44 + numTables * 20) {
            throw new IOException("Invalid WOFF1 table directory");
        }

        final class WoffTable {
            int tag;
            int offset;
            int compLength;
            int origLength;
            int origChecksum;
            byte[] decoded;
            int outOffset;
        }

        WoffTable[] tables = new WoffTable[numTables];
        for (int i = 0; i < numTables; i++) {
            WoffTable t = new WoffTable();
            t.tag = in.getInt();
            t.offset = in.getInt();
            t.compLength = in.getInt();
            t.origLength = in.getInt();
            t.origChecksum = in.getInt();
            if (t.offset < 0 || t.compLength < 0 || t.origLength < 0 || (long) t.offset + t.compLength > woff.length) {
                throw new IOException("WOFF1 table bounds out of range");
            }
            tables[i] = t;
        }

        Arrays.sort(tables, Comparator.comparingLong(t -> t.tag & 0xFFFFFFFFL));

        int dataCursor = 12 + numTables * 16;
        for (WoffTable t : tables) {
            byte[] out = new byte[t.origLength];
            if (t.compLength < t.origLength) {
                Inflater inf = new Inflater();
                try {
                    inf.setInput(woff, t.offset, t.compLength);
                    int n = inf.inflate(out);
                    if (n != t.origLength) {
                        throw new IOException("WOFF1 inflate length mismatch: " + n + " != " + t.origLength);
                    }
                } catch (Exception e) {
                    throw new IOException("WOFF1 inflate failed", e);
                } finally {
                    inf.end();
                }
            } else {
                System.arraycopy(woff, t.offset, out, 0, Math.min(t.compLength, t.origLength));
            }
            t.decoded = out;
            t.outOffset = dataCursor;
            int paddedLen = (t.origLength + 3) & ~3;
            dataCursor += paddedLen;
        }

        int maxPow2 = Integer.highestOneBit(numTables);
        int searchRange = maxPow2 * 16;
        int entrySelector = Integer.numberOfTrailingZeros(maxPow2);
        int rangeShift = numTables * 16 - searchRange;

        ByteBuffer out = ByteBuffer.allocate(dataCursor).order(ByteOrder.BIG_ENDIAN);
        out.putInt(flavor);
        out.putShort((short) numTables);
        out.putShort((short) searchRange);
        out.putShort((short) entrySelector);
        out.putShort((short) rangeShift);

        for (WoffTable t : tables) {
            out.putInt(t.tag);
            out.putInt(t.origChecksum);
            out.putInt(t.outOffset);
            out.putInt(t.origLength);
        }

        for (WoffTable t : tables) {
            out.position(t.outOffset);
            out.put(t.decoded);
        }
        return out.array();
    }

    private static void ensureFallbacksLoaded() {
        if (fallbacksLoaded) return;
        synchronized (UnifiedFontManager.class) {
            if (fallbacksLoaded) return;
            fallbackLatin = loadFallbackFontResource("/fonts/fallback-latin.ttf");
            fallbackCjk = loadFallbackFontResource("/fonts/fallback-cjk.ttf");
            fallbacksLoaded = true;
        }
    }

    private static Font loadFallbackFontResource(String resourcePath) {
        try (InputStream is = UnifiedFontManager.class.getResourceAsStream(resourcePath)) {
            if (is != null) {
                return Font.createFont(Font.TRUETYPE_FONT, is);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /**
     * Resolves an AWT Font capable of displaying the requested Unicode code point.
     * Falls back seamlessly from the primary font to bundled Latin/Vietnamese Noto Sans,
     * then bundled Droid Sans Fallback (CJK), then OS logical Sans/Dialog.
     */
    public static Font resolveAwtFontForCodePoint(Font primary, int codePoint, float size) {
        if (primary != null && primary.canDisplay(codePoint)) {
            return primary.deriveFont(size);
        }
        ensureFallbacksLoaded();
        int style = primary != null ? primary.getStyle() : Font.PLAIN;
        if (fallbackLatin != null && fallbackLatin.canDisplay(codePoint)) {
            return fallbackLatin.deriveFont(style, size);
        }
        if (fallbackCjk != null && fallbackCjk.canDisplay(codePoint)) {
            return fallbackCjk.deriveFont(style, size);
        }
        Font sans = new Font(Font.SANS_SERIF, style, 12);
        if (sans.canDisplay(codePoint)) {
            return sans.deriveFont(size);
        }
        Font dialog = new Font(Font.DIALOG, style, 12);
        if (dialog.canDisplay(codePoint)) {
            return dialog.deriveFont(size);
        }
        return primary != null ? primary.deriveFont(size) : sans.deriveFont(size);
    }

    public static String[] getSystemFontFamilies() {
        String[] cached = cachedSystemFamilies;
        if (cached != null) return cached;
        try {
            String[] fams = GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames();
            Arrays.sort(fams, String.CASE_INSENSITIVE_ORDER);
            cachedSystemFamilies = fams;
            return fams;
        } catch (Throwable t) {
            cachedSystemFamilies = new String[0];
            return cachedSystemFamilies;
        }
    }

    /**
     * Extracts a bundled font resource (e.g. "fonts/fallback-latin.ttf") to ~/.aveecraft/.cache/fonts/
     * so native libraries like Dear ImGui can load it directly from disk.
     */
    public static File ensureBundledFontExtracted(String resourceName) {
        String clean = resourceName.startsWith("/") ? resourceName.substring(1) : resourceName;
        String baseName = new File(clean).getName();
        File cacheDir = new File(new File(new File(System.getProperty("user.home", "."), ".aveecraft"), ".cache"), "fonts");
        cacheDir.mkdirs();
        File target = new File(cacheDir, baseName);
        try (InputStream is = UnifiedFontManager.class.getResourceAsStream("/" + clean)) {
            if (is == null) return null;
            byte[] bytes = is.readAllBytes();
            if (target.isFile() && target.length() == bytes.length) {
                return target;
            }
            try (FileOutputStream fos = new FileOutputStream(target)) {
                fos.write(bytes);
            }
            return target;
        } catch (Exception e) {
            return target.isFile() ? target : null;
        }
    }
}
