package com.daaw.avee.comp.Visualizer.Graphic;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

/**
 * Fullscreen GPU shader pass converting premultiplied FBO pixels into straight
 * (unpremultiplied) RGBA with optional Y-flip, ensuring fringe-free transparent PNGs
 * and FFmpeg {@code yuva420p} encodes.
 */
public final class AlphaUnpremultiplyPass implements AutoCloseable {
    private static final String VERT_SRC =
            "attribute vec2 aPos;\n"
                    + "varying vec2 vUv;\n"
                    + "uniform float uFlipY;\n"
                    + "void main() {\n"
                    + "  float u = (aPos.x + 1.0) * 0.5;\n"
                    + "  float v = (aPos.y + 1.0) * 0.5;\n"
                    + "  vUv = vec2(u, uFlipY > 0.5 ? (1.0 - v) : v);\n"
                    + "  gl_Position = vec4(aPos, 0.0, 1.0);\n"
                    + "}\n";

    private static final String FRAG_SRC =
            "varying vec2 vUv;\n"
                    + "uniform sampler2D uTex;\n"
                    + "void main() {\n"
                    + "  vec4 c = texture2D(uTex, vUv);\n"
                    + "  float a = c.a;\n"
                    + "  vec3 rgb = a > 0.0019 ? clamp(c.rgb / a, 0.0, 1.0) : vec3(0.0);\n"
                    + "  gl_FragColor = vec4(rgb, a);\n"
                    + "}\n";

    private int program = 0;
    private int vbo = 0;
    private int aPosLoc = -1;
    private int uTexLoc = -1;
    private int uFlipYLoc = -1;

    private void ensureInit() {
        if (program != 0) return;

        int vs = compile(GL20.GL_VERTEX_SHADER, VERT_SRC);
        int fs = compile(GL20.GL_FRAGMENT_SHADER, FRAG_SRC);
        int prog = GL20.glCreateProgram();
        GL20.glAttachShader(prog, vs);
        GL20.glAttachShader(prog, fs);
        GL20.glLinkProgram(prog);
        GL20.glDeleteShader(vs);
        GL20.glDeleteShader(fs);
        if (GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS) == 0) {
            String log = GL20.glGetProgramInfoLog(prog);
            GL20.glDeleteProgram(prog);
            throw new IllegalStateException("AlphaUnpremultiplyPass link failed: " + log);
        }

        program = prog;
        aPosLoc = GL20.glGetAttribLocation(prog, "aPos");
        uTexLoc = GL20.glGetUniformLocation(prog, "uTex");
        uFlipYLoc = GL20.glGetUniformLocation(prog, "uFlipY");

        float[] quad = {
                -1f, -1f,
                 1f, -1f,
                 1f,  1f,
                -1f, -1f,
                 1f,  1f,
                -1f,  1f
        };
        FloatBuffer fb = ByteBuffer.allocateDirect(quad.length * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer();
        fb.put(quad).flip();

        vbo = GL15.glGenBuffers();
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, fb, GL15.GL_STATIC_DRAW);
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
    }

    private static int compile(int type, String src) {
        int s = GL20.glCreateShader(type);
        GL20.glShaderSource(s, src);
        GL20.glCompileShader(s);
        if (GL20.glGetShaderi(s, GL20.GL_COMPILE_STATUS) == 0) {
            String log = GL20.glGetShaderInfoLog(s);
            GL20.glDeleteShader(s);
            throw new IllegalStateException("AlphaUnpremultiplyPass shader compile failed: " + log);
        }
        return s;
    }

    public void blit(int srcTex, int dstFbo, int width, int height, boolean flipY) {
        if (srcTex == 0 || width <= 0 || height <= 0) return;
        ensureInit();

        boolean wasBlend = GL11.glIsEnabled(GL11.GL_BLEND);
        boolean wasDepth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        boolean wasCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);

        if (wasBlend) GL11.glDisable(GL11.GL_BLEND);
        if (wasDepth) GL11.glDisable(GL11.GL_DEPTH_TEST);
        if (wasCull) GL11.glDisable(GL11.GL_CULL_FACE);

        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, dstFbo);
        GL11.glViewport(0, 0, width, height);
        GL11.glClearColor(0f, 0f, 0f, 0f);
        GL11.glClear(GL11.GL_COLOR_BUFFER_BIT);

        GL20.glUseProgram(program);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, srcTex);
        if (uTexLoc >= 0) GL20.glUniform1i(uTexLoc, 0);
        if (uFlipYLoc >= 0) GL20.glUniform1f(uFlipYLoc, flipY ? 1.0f : 0.0f);

        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
        if (aPosLoc >= 0) {
            GL20.glEnableVertexAttribArray(aPosLoc);
            GL20.glVertexAttribPointer(aPosLoc, 2, GL11.GL_FLOAT, false, 0, 0L);
        }
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 6);
        if (aPosLoc >= 0) {
            GL20.glDisableVertexAttribArray(aPosLoc);
        }

        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        GL20.glUseProgram(0);
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);

        if (wasCull) GL11.glEnable(GL11.GL_CULL_FACE);
        if (wasDepth) GL11.glEnable(GL11.GL_DEPTH_TEST);
        if (wasBlend) GL11.glEnable(GL11.GL_BLEND);
    }

    public void dispose() {
        if (vbo != 0) {
            GL15.glDeleteBuffers(vbo);
            vbo = 0;
        }
        if (program != 0) {
            GL20.glDeleteProgram(program);
            program = 0;
        }
        aPosLoc = -1;
        uTexLoc = -1;
        uFlipYLoc = -1;
    }

    @Override
    public void close() {
        dispose();
    }
}
