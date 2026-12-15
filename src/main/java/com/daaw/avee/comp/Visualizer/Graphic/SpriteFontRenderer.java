package com.daaw.avee.comp.Visualizer.Graphic;

import com.daaw.avee.Common.Vec2f;
import com.daaw.avee.Common.Vec2i;
import com.daaw.avee.Common.Vec3f;
import com.daaw.avee.comp.Visualizer.Graphic.SpriteFont;

/* loaded from: classes.dex */
public class SpriteFontRenderer {
    private BufferRenderer bufferRenderer;

    public SpriteFontRenderer(BufferRenderer bufferRenderer) {
        this.bufferRenderer = bufferRenderer;
    }

    public Vec2i measureTextBounds(SpriteFont spriteFont, String str) {
        if (str == null || str.isEmpty()) {
            return new Vec2i(0, (int) spriteFont.fontMaxHeight());
        }
        String norm = SpriteFont.normalizeText(str);
        int len = norm.length();
        int firstCp = norm.codePointAt(0);
        int firstCc = Character.charCount(firstCp);
        SpriteFont.Glyph firstGlyph = spriteFont.getSpriteDescByCodePoint(firstCp);
        if (firstCc >= len) {
            return new Vec2i((int) (Math.max(0.0f, firstGlyph.visualXOffset) + firstGlyph.spaceWidth), (int) spriteFont.fontMaxHeight());
        }
        float f2 = firstGlyph.visualXOffset >= 0.0f ? firstGlyph.visualXOffset : 0.0f;
        int i = firstCc;
        SpriteFont.Glyph lastGlyph = firstGlyph;
        while (i < len) {
            int cp = norm.codePointAt(i);
            int cc = Character.charCount(cp);
            SpriteFont.Glyph g = spriteFont.getSpriteDescByCodePoint(cp);
            if (i + cc < len) {
                f2 += g.spaceWidth;
            } else {
                lastGlyph = g;
            }
            i += cc;
        }
        return new Vec2i((int) (f2 + lastGlyph.visualXOffset + lastGlyph.spaceWidth), (int) spriteFont.fontMaxHeight());
    }

    public Vec2i measureText(SpriteFont spriteFont, String str) {
        if (str == null || str.isEmpty()) {
            return new Vec2i(0, (int) spriteFont.fontHeight());
        }
        String norm = SpriteFont.normalizeText(str);
        float f = 0.0f;
        int len = norm.length();
        for (int i = 0; i < len; ) {
            int cp = norm.codePointAt(i);
            f += spriteFont.getSpriteDescByCodePoint(cp).spaceWidth;
            i += Character.charCount(cp);
        }
        return new Vec2i((int) f, (int) spriteFont.fontHeight());
    }

    public int measureTextY(SpriteFont spriteFont) {
        return (int) spriteFont.fontHeight();
    }

    public void flush(RenderState renderState) {
        this.bufferRenderer.flush(renderState);
    }

    public void drawText(RenderState renderState, SpriteFont spriteFont, Vec3f vec3f, String str, int i, RenderPassData renderPassData) {
        drawText(renderState, spriteFont, vec3f, str, i, 0, false, 0, 0, 0, 0, renderPassData);
    }

    public void drawText(RenderState renderState, SpriteFont spriteFont, Vec3f vec3f, String str, int i, int i2, RenderPassData renderPassData) {
        drawText(renderState, spriteFont, vec3f, str, i, i2, false, 0, 0, 0, 0, renderPassData);
    }

    public void drawText(RenderState renderState, SpriteFont spriteFont, Vec3f vec3f, String str, int i, int i2, boolean z, int i3, int i4, int i5, int i6, RenderPassData renderPassData) {
        if (str == null || str.isEmpty()) {
            return;
        }
        String norm = SpriteFont.normalizeText(str);
        int length = norm.length();
        float f2 = vec3f.x;
        float f3 = vec3f.y;
        float f4 = i3 + i5;
        float f5 = i4 + i6;
        Vec2f uv0 = new Vec2f(0.0f, 0.0f);
        Vec2f uv1 = new Vec2f(0.0f, 0.0f);
        float texW = spriteFont.textureDim().x;
        float texH = spriteFont.textureDim().y;

        if (!z) {
            float curY = f3;
            float curX = f2;
            int idx = i2;
            while (idx < length) {
                int cp = norm.codePointAt(idx);
                int cc = Character.charCount(cp);
                if (cp == '\n') {
                    curY += spriteFont.fontHeight();
                    curX = f2;
                } else {
                    SpriteFont.Glyph g = spriteFont.getSpriteDescByCodePoint(cp);
                    uv0.x = g.x / texW;
                    uv0.y = g.y / texH;
                    uv1.x = (g.x + g.width) / texW;
                    uv1.y = (g.y + g.height) / texH;
                    this.bufferRenderer.drawRectangleRightBottomWH(
                            renderState,
                            g.visualXOffset + curX,
                            (g.visualYOffset + curY) - g.height,
                            1.0f,
                            g.width,
                            g.height,
                            i,
                            uv0,
                            uv1,
                            renderPassData,
                            false);
                    curX += g.spaceWidth;
                }
                idx += cc;
            }
            return;
        }

        float curX = f2;
        float curY = f3;
        int idx = i2;
        while (idx < length) {
            int cp = norm.codePointAt(idx);
            int cc = Character.charCount(cp);
            if (cp == '\n') {
                curY += spriteFont.fontHeight();
                curX = f2;
            } else {
                SpriteFont.Glyph g = spriteFont.getSpriteDescByCodePoint(cp);
                float clipL = Math.max(0.0f, i3 - curX);
                float clipT = Math.max(0.0f, i4 - curY);
                float clipR = Math.max(0.0f, (g.width + curX) - f4);
                float clipB = Math.max(0.0f, (g.height + curY) - f5);
                if (clipL <= g.width && clipR <= g.width && clipT <= g.height && clipB <= g.height) {
                    float dx = curX + clipL;
                    float sx = g.x + clipL;
                    float sy = g.y + clipT;
                    float sw = g.width - clipR;
                    float sh = g.height - clipB;
                    uv0.x = sx / texW;
                    uv0.y = sy / texH;
                    uv1.x = (sx + sw) / texW;
                    uv1.y = (sy + sh) / texH;
                    this.bufferRenderer.drawRectangleRightBottomWH(
                            renderState,
                            dx,
                            curY + clipT,
                            1.0f,
                            sw,
                            sh,
                            i,
                            uv0,
                            uv1,
                            renderPassData,
                            false);
                    curX = dx + g.spaceWidth;
                } else {
                    curX += g.spaceWidth;
                }
            }
            idx += cc;
        }
    }
}
