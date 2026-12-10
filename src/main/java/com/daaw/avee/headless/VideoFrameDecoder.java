package com.daaw.avee.headless;

import android.opengl.GLES20;
import com.daaw.avee.Common.tlog;
import com.daaw.avee.Design.VisualizerExporterDesign;
import com.daaw.avee.comp.AlbumArt.AlbumArtCore;
import com.daaw.avee.comp.Visualizer.Graphic.RenderState;
import com.daaw.avee.comp.Visualizer.Graphic.VFrameBuffer;
import com.daaw.avee.editor.FfmpegLocator;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import mdesl.graphics.Texture;
import org.lwjgl.opengl.GL11;

public class VideoFrameDecoder {
    private static final int PREVIEW_RING_SLOTS = 4;
    private static final long PREVIEW_LOOKAHEAD_US = 250_000L;
    private static final long SEEK_FORWARD_THRESHOLD_US = 1_500_000L;

    // Quad maps FBO Y (+1 = screen-top via AtlasTexture) to top of raw FFmpeg frame (v = 0)
    // and FBO Y (-1 = screen-bottom) to bottom of raw FFmpeg frame (v = 1), matching GPU-side vflip.
    private static final float[] QUAD_COORDS = {
            -1.0f, -1.0f, 0.0f, 1.0f,
             1.0f, -1.0f, 1.0f, 1.0f,
            -1.0f,  1.0f, 0.0f, 0.0f,
             1.0f,  1.0f, 1.0f, 0.0f
    };

    private static final String BLIT_VERT =
            "attribute vec2 aPos;\n" +
            "attribute vec2 aTex;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "    vTex = aTex;\n" +
            "    gl_Position = vec4(aPos, 0.0, 1.0);\n" +
            "}\n";

    private static final String YUV_FRAG =
            "varying vec2 vTex;\n" +
            "uniform sampler2D uTexY;\n" +
            "uniform sampler2D uTexU;\n" +
            "uniform sampler2D uTexV;\n" +
            "uniform float uBt709;\n" +
            "uniform float uFullRange;\n" +
            "void main() {\n" +
            "    float yRaw = texture2D(uTexY, vTex).r;\n" +
            "    float uRaw = texture2D(uTexU, vTex).r;\n" +
            "    float vRaw = texture2D(uTexV, vTex).r;\n" +
            "    float y = mix((yRaw - 0.0627451) * 1.1643836, yRaw, uFullRange);\n" +
            "    float u = mix((uRaw - 0.5019608) * 1.1383929, uRaw - 0.5019608, uFullRange);\n" +
            "    float v = mix((vRaw - 0.5019608) * 1.1383929, vRaw - 0.5019608, uFullRange);\n" +
            "    vec3 rgb601 = vec3(y + 1.402 * v, y - 0.344136 * u - 0.714136 * v, y + 1.772 * u);\n" +
            "    vec3 rgb709 = vec3(y + 1.5748 * v, y - 0.187324 * u - 0.468124 * v, y + 1.8556 * u);\n" +
            "    vec3 rgb = clamp(mix(rgb601, rgb709, uBt709), 0.0, 1.0);\n" +
            "    gl_FragColor = vec4(rgb, 1.0);\n" +
            "}\n";

    private static final String RGBA_FRAG =
            "varying vec2 vTex;\n" +
            "uniform sampler2D uTex;\n" +
            "void main() {\n" +
            "    gl_FragColor = texture2D(uTex, vTex);\n" +
            "}\n";

    private final String rawPath;
    private File sourceFile;

    private int sourceWidth = 640;
    private int sourceHeight = 360;
    private double sourceFps = 30.0;
    private long durationUs = 0L;
    private boolean probed = false;
    private boolean failed = false;
    private boolean isVp9 = false;
    private boolean hasAlpha = false;
    private boolean useBt709 = false;
    private boolean useFullRange = false;

    private boolean configured = false;
    private boolean configuredForExport = false;
    private int width = 640;
    private int height = 360;
    private double streamFps = 30.0;
    private long frameDurationUs = 33333L;
    private int frameBytes = 0;

    // GL objects (only touched on GL thread)
    private VFrameBuffer videoFbo;
    private int texY = 0;
    private int texU = 0;
    private int texV = 0;
    private int texRgba = 0;
    private int yuvProgram = 0;
    private int rgbaProgram = 0;
    private FloatBuffer quadBuffer;
    private ByteBuffer uploadBuf;
    private boolean hasUploadedFrame = false;
    private long uploadedPtsUs = Long.MIN_VALUE;

    // Synchronous streaming pipe state (used in export mode)
    private Process syncPipeProc;
    private InputStream syncPipeIn;
    private long syncPipeStartUs = 0L;
    private long syncPipeFrameIdx = 0L;
    private long syncCursorPtsUs = Long.MIN_VALUE;
    private long syncNextExpectedPtsUs = 0L;
    private boolean syncPipeEof = false;
    private byte[] syncFrameBuf;

    // Asynchronous ring-buffer streaming state (used in live preview mode)
    private final Object decodeLock = new Object();
    private Thread decodeThread;
    private volatile boolean previewClosed = false;
    private byte[][] ringSlots;
    private final long[] slotPtsUs = new long[PREVIEW_RING_SLOTS];
    private final boolean[] slotValid = new boolean[PREVIEW_RING_SLOTS];
    private int ringWriteIdx = 0;
    private long requestedTimeUs = 0L;
    private long decoderCursorPtsUs = 0L;
    private boolean seekRequested = false;
    private long pendingSeekUs = 0L;
    private byte[] uploadCopyBuf;

    public VideoFrameDecoder(String path) {
        this.rawPath = path != null ? path : "";
    }

    public static boolean isVideoPath(String path) {
        if (path == null) return false;
        String lower = path.trim().toLowerCase(Locale.ROOT);
        return lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".webm")
                || lower.endsWith(".mov") || lower.endsWith(".m4v") || lower.endsWith(".avi")
                || lower.endsWith(".flv") || lower.endsWith(".3gp") || lower.endsWith(".mpeg")
                || lower.endsWith(".mpg") || lower.endsWith(".gif");
    }

    public int getWidth() {
        ensureProbed();
        return configured ? width : sourceWidth;
    }

    public int getHeight() {
        ensureProbed();
        return configured ? height : sourceHeight;
    }

    private boolean ensureProbed() {
        if (probed) return !failed;
        probed = true;
        sourceFile = AlbumArtCore.resolveLocalOrFile(rawPath);
        if (sourceFile == null || !sourceFile.exists() || !sourceFile.isFile()) {
            failed = true;
            return false;
        }
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    FfmpegLocator.ffprobe(), "-v", "error", "-select_streams", "v:0",
                    "-show_entries", "stream=codec_name,pix_fmt,color_range,color_space,width,height,avg_frame_rate,r_frame_rate,duration",
                    "-show_entries", "stream_tags=alpha_mode",
                    "-show_entries", "format=duration",
                    "-of", "default=noprint_wrappers=1",
                    sourceFile.getAbsolutePath());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes()).trim();
            p.waitFor();

            String pixFmt = "";
            String alphaMode = "";
            String colorSpace = "";
            String colorRange = "";
            double avgFps = 0.0;
            double rFps = 0.0;

            String[] lines = out.split("\\R");
            for (String rawLine : lines) {
                String line = rawLine.trim();
                if (line.startsWith("codec_name=")) {
                    String codec = line.substring("codec_name=".length()).trim();
                    isVp9 = "vp9".equalsIgnoreCase(codec);
                } else if (line.startsWith("pix_fmt=")) {
                    pixFmt = line.substring("pix_fmt=".length()).trim().toLowerCase(Locale.ROOT);
                } else if (line.startsWith("TAG:alpha_mode=") || line.startsWith("tag:alpha_mode=")) {
                    alphaMode = line.substring(line.indexOf('=') + 1).trim();
                } else if (line.startsWith("color_space=")) {
                    colorSpace = line.substring("color_space=".length()).trim().toLowerCase(Locale.ROOT);
                } else if (line.startsWith("color_range=")) {
                    colorRange = line.substring("color_range=".length()).trim().toLowerCase(Locale.ROOT);
                } else if (line.startsWith("width=")) {
                    try {
                        sourceWidth = Math.max(2, Integer.parseInt(line.substring("width=".length()).trim()) & ~1);
                    } catch (NumberFormatException ignored) {}
                } else if (line.startsWith("height=")) {
                    try {
                        sourceHeight = Math.max(2, Integer.parseInt(line.substring("height=".length()).trim()) & ~1);
                    } catch (NumberFormatException ignored) {}
                } else if (line.startsWith("avg_frame_rate=")) {
                    avgFps = parseFrameRate(line.substring("avg_frame_rate=".length()).trim());
                } else if (line.startsWith("r_frame_rate=")) {
                    rFps = parseFrameRate(line.substring("r_frame_rate=".length()).trim());
                } else if (line.startsWith("duration=") && durationUs <= 0L) {
                    String val = line.substring("duration=".length()).trim();
                    if (!val.isEmpty() && !"N/A".equalsIgnoreCase(val)) {
                        try {
                            double sec = Double.parseDouble(val);
                            if (sec > 0.0) {
                                durationUs = (long) (sec * 1_000_000.0);
                            }
                        } catch (NumberFormatException ignored) {}
                    }
                }
            }

            boolean isGif = rawPath.toLowerCase(Locale.ROOT).endsWith(".gif");
            hasAlpha = isVp9 || isGif || "1".equals(alphaMode) || pixFmtContainsAlpha(pixFmt);
            useBt709 = "bt709".equals(colorSpace) || (colorSpace.isEmpty() && (sourceWidth >= 1280 || sourceHeight >= 720));
            useFullRange = "pc".equals(colorRange) || pixFmt.startsWith("yuvj");

            double chosenFps = avgFps > 0.0 ? avgFps : (rFps > 0.0 ? rFps : 30.0);
            sourceFps = Math.max(1.0, Math.min(240.0, chosenFps));
            return true;
        } catch (Throwable t) {
            tlog.w("ffprobe failed for " + rawPath + ": " + t.getMessage());
            failed = true;
            return false;
        }
    }

    private static double parseFrameRate(String frac) {
        if (frac == null || frac.isEmpty() || "N/A".equalsIgnoreCase(frac)) return 0.0;
        try {
            int slash = frac.indexOf('/');
            if (slash > 0) {
                double num = Double.parseDouble(frac.substring(0, slash).trim());
                double den = Double.parseDouble(frac.substring(slash + 1).trim());
                if (den > 0.0 && num > 0.0) {
                    double r = num / den;
                    return (r >= 1.0 && r <= 240.0) ? r : 0.0;
                }
                return 0.0;
            }
            double r = Double.parseDouble(frac);
            return (r >= 1.0 && r <= 240.0) ? r : 0.0;
        } catch (NumberFormatException ignored) {
            return 0.0;
        }
    }

    private static boolean pixFmtContainsAlpha(String pixFmt) {
        if (pixFmt == null || pixFmt.isEmpty()) return false;
        return pixFmt.contains("yuva")
                || pixFmt.contains("rgba")
                || pixFmt.contains("bgra")
                || pixFmt.contains("argb")
                || pixFmt.contains("abgr")
                || pixFmt.contains("gbrap")
                || pixFmt.equals("pal8");
    }

    private boolean ensureConfigured(RenderState renderState, boolean exporting) {
        if (!ensureProbed()) return false;
        if (configured && configuredForExport == exporting) {
            return true;
        }

        stopDecodePipeline();
        releaseGlTargetsOnly();

        int maxDim;
        if (exporting) {
            maxDim = 4096;
            streamFps = Math.max(1.0, Math.min(120.0, sourceFps));
        } else {
            int screenMax = renderState != null
                    ? Math.max(renderState.getScreenWidth(), renderState.getScreenHeight())
                    : 1280;
            maxDim = Math.min(1280, Math.max(640, screenMax));
            streamFps = Math.max(1.0, Math.min(60.0, sourceFps));
        }

        int targetW = sourceWidth;
        int targetH = sourceHeight;
        if (targetW > maxDim || targetH > maxDim) {
            float s = Math.min((float) maxDim / targetW, (float) maxDim / targetH);
            targetW = Math.max(2, Math.round(targetW * s) & ~1);
            targetH = Math.max(2, Math.round(targetH * s) & ~1);
        }
        width = Math.max(2, targetW & ~1);
        height = Math.max(2, targetH & ~1);
        frameDurationUs = Math.max(1000L, Math.round(1_000_000.0 / streamFps));
        frameBytes = hasAlpha ? (width * height * 4) : (width * height * 3 / 2);

        configured = true;
        configuredForExport = exporting;
        hasUploadedFrame = false;
        uploadedPtsUs = Long.MIN_VALUE;
        return true;
    }

    public VFrameBuffer getFrameAtTime(RenderState renderState, long targetTimeUs, boolean loop) {
        boolean exporting = VisualizerExporterDesign.isExporting();
        if (!ensureConfigured(renderState, exporting)) return null;

        long effectiveUs = Math.max(0L, targetTimeUs);
        if (durationUs > 0L) {
            if (loop) {
                effectiveUs = effectiveUs % durationUs;
            } else if (effectiveUs > durationUs) {
                effectiveUs = durationUs;
            }
            if (durationUs > 20000L) {
                effectiveUs = Math.min(effectiveUs, durationUs - 1000L);
            }
        }

        if (exporting) {
            return getFrameSyncExport(renderState, effectiveUs);
        }
        return getFrameAsyncPreview(renderState, effectiveUs);
    }

    private VFrameBuffer getFrameSyncExport(RenderState renderState, long effectiveUs) {
        long halfStepTol = Math.min(1000L, frameDurationUs / 4L);
        if (videoFbo != null && hasUploadedFrame
                && effectiveUs >= uploadedPtsUs
                && effectiveUs < syncNextExpectedPtsUs - halfStepTol) {
            return videoFbo;
        }

        boolean needSeek = (syncPipeProc == null)
                || effectiveUs < (syncCursorPtsUs - frameDurationUs)
                || (syncCursorPtsUs != Long.MIN_VALUE && (effectiveUs - syncCursorPtsUs) > SEEK_FORWARD_THRESHOLD_US);

        if (needSeek) {
            openSyncPipe(effectiveUs);
        }

        if (syncFrameBuf == null || syncFrameBuf.length != frameBytes) {
            syncFrameBuf = new byte[frameBytes];
        }

        boolean gotNewFrame = false;
        if (syncPipeIn != null && !syncPipeEof) {
            while (!syncPipeEof) {
                boolean ok = readFully(syncPipeIn, syncFrameBuf, frameBytes);
                if (!ok) {
                    syncPipeEof = true;
                    closeSyncPipe();
                    break;
                }
                long framePts = syncPipeStartUs + Math.round((syncPipeFrameIdx * 1_000_000.0) / streamFps);
                syncPipeFrameIdx++;
                syncCursorPtsUs = framePts;
                syncNextExpectedPtsUs = syncPipeStartUs + Math.round((syncPipeFrameIdx * 1_000_000.0) / streamFps);
                gotNewFrame = true;
                if (syncNextExpectedPtsUs - halfStepTol > effectiveUs) {
                    break;
                }
            }
        }

        if (gotNewFrame) {
            uploadFrameToFbo(renderState, syncFrameBuf, syncCursorPtsUs);
        }
        return videoFbo;
    }

    private VFrameBuffer getFrameAsyncPreview(RenderState renderState, long effectiveUs) {
        long halfStepTol = Math.min(1000L, frameDurationUs / 4L);
        if (videoFbo != null && hasUploadedFrame
                && effectiveUs >= uploadedPtsUs
                && effectiveUs < uploadedPtsUs + frameDurationUs - halfStepTol) {
            return videoFbo;
        }

        ensurePreviewThreadStarted(effectiveUs);

        boolean uploadedFromRing = false;
        long selectedPts = Long.MIN_VALUE;

        synchronized (decodeLock) {
            boolean needSeek = (effectiveUs < decoderCursorPtsUs - frameDurationUs * 2L)
                    || (effectiveUs - decoderCursorPtsUs > SEEK_FORWARD_THRESHOLD_US);
            if (needSeek && (!seekRequested || Math.abs(pendingSeekUs - effectiveUs) > frameDurationUs * 2L)) {
                seekRequested = true;
                pendingSeekUs = effectiveUs;
                decoderCursorPtsUs = effectiveUs;
                Arrays.fill(slotValid, false);
            }
            requestedTimeUs = effectiveUs;
            decodeLock.notifyAll();

            // Wait briefly ONLY on the very first frame so initial render / headless tests have an immediate image
            if (!hasUploadedFrame) {
                long deadline = System.currentTimeMillis() + 1500L;
                while (!previewClosed && findBestSlotLocked(effectiveUs, halfStepTol) < 0) {
                    long rem = deadline - System.currentTimeMillis();
                    if (rem <= 0L) break;
                    try {
                        decodeLock.wait(rem);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }

            int bestSlot = findBestSlotLocked(effectiveUs, halfStepTol);
            if (bestSlot >= 0) {
                long pts = slotPtsUs[bestSlot];
                if (!hasUploadedFrame || pts != uploadedPtsUs) {
                    if (uploadCopyBuf == null || uploadCopyBuf.length != frameBytes) {
                        uploadCopyBuf = new byte[frameBytes];
                    }
                    System.arraycopy(ringSlots[bestSlot], 0, uploadCopyBuf, 0, frameBytes);
                    selectedPts = pts;
                    uploadedFromRing = true;
                }
            }
        }

        if (uploadedFromRing) {
            uploadFrameToFbo(renderState, uploadCopyBuf, selectedPts);
        }
        return videoFbo;
    }

    private int findBestSlotLocked(long targetUs, long halfStepTol) {
        int bestLe = -1;
        long bestLePts = Long.MIN_VALUE;
        int earliest = -1;
        long earliestPts = Long.MAX_VALUE;

        for (int i = 0; i < PREVIEW_RING_SLOTS; i++) {
            if (!slotValid[i]) continue;
            long pts = slotPtsUs[i];
            if (pts <= targetUs + halfStepTol && pts >= bestLePts) {
                bestLePts = pts;
                bestLe = i;
            }
            if (pts < earliestPts) {
                earliestPts = pts;
                earliest = i;
            }
        }
        return bestLe >= 0 ? bestLe : earliest;
    }

    private void ensurePreviewThreadStarted(long initialSeekUs) {
        if (decodeThread != null && decodeThread.isAlive()) return;
        synchronized (decodeLock) {
            previewClosed = false;
            if (ringSlots == null || ringSlots.length != PREVIEW_RING_SLOTS || ringSlots[0].length != frameBytes) {
                ringSlots = new byte[PREVIEW_RING_SLOTS][frameBytes];
            }
            Arrays.fill(slotValid, false);
            ringWriteIdx = 0;
            requestedTimeUs = initialSeekUs;
            decoderCursorPtsUs = initialSeekUs;
            seekRequested = true;
            pendingSeekUs = initialSeekUs;

            decodeThread = new Thread(this::previewDecodeLoop, "AveeVideoDecoder");
            decodeThread.setDaemon(true);
            decodeThread.start();
        }
    }

    private void previewDecodeLoop() {
        Process proc = null;
        InputStream in = null;
        long pipeStartUs = 0L;
        long frameIdx = 0L;
        boolean pipeEof = false;
        byte[] scratch = new byte[frameBytes];

        try {
            while (!previewClosed) {
                long doSeekTo = -1L;
                synchronized (decodeLock) {
                    while (!previewClosed && !seekRequested
                            && (pipeEof || decoderCursorPtsUs > requestedTimeUs + PREVIEW_LOOKAHEAD_US)) {
                        try {
                            decodeLock.wait(25L);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                    if (previewClosed) break;
                    if (seekRequested) {
                        doSeekTo = Math.max(0L, pendingSeekUs);
                        seekRequested = false;
                    }
                }

                if (doSeekTo >= 0L || proc == null) {
                    closeProcessQuietly(in, proc);
                    proc = null;
                    in = null;
                    pipeStartUs = Math.max(0L, doSeekTo >= 0L ? doSeekTo : 0L);
                    frameIdx = 0L;
                    pipeEof = false;
                    try {
                        proc = startFfmpegPipeProcess(pipeStartUs, configuredForExport);
                        in = proc.getInputStream();
                    } catch (Throwable t) {
                        tlog.w("VideoFrameDecoder pipe start failed: " + t.getMessage());
                        pipeEof = true;
                        synchronized (decodeLock) {
                            decodeLock.notifyAll();
                        }
                        continue;
                    }
                }

                boolean ok = readFully(in, scratch, frameBytes);
                if (!ok) {
                    pipeEof = true;
                    closeProcessQuietly(in, proc);
                    proc = null;
                    in = null;
                    synchronized (decodeLock) {
                        decodeLock.notifyAll();
                    }
                    continue;
                }

                long ptsUs = pipeStartUs + Math.round((frameIdx * 1_000_000.0) / streamFps);
                frameIdx++;

                synchronized (decodeLock) {
                    if (previewClosed || seekRequested) {
                        continue;
                    }
                    System.arraycopy(scratch, 0, ringSlots[ringWriteIdx], 0, frameBytes);
                    slotPtsUs[ringWriteIdx] = ptsUs;
                    slotValid[ringWriteIdx] = true;
                    ringWriteIdx = (ringWriteIdx + 1) % PREVIEW_RING_SLOTS;
                    decoderCursorPtsUs = ptsUs;
                    decodeLock.notifyAll();
                }
            }
        } finally {
            closeProcessQuietly(in, proc);
        }
    }

    private void openSyncPipe(long seekUs) {
        closeSyncPipe();
        try {
            syncPipeStartUs = Math.max(0L, seekUs);
            syncPipeFrameIdx = 0L;
            syncCursorPtsUs = Long.MIN_VALUE;
            syncNextExpectedPtsUs = syncPipeStartUs;
            syncPipeEof = false;
            syncPipeProc = startFfmpegPipeProcess(syncPipeStartUs, true);
            syncPipeIn = syncPipeProc.getInputStream();
        } catch (Throwable t) {
            tlog.w("VideoFrameDecoder sync pipe failed: " + t.getMessage());
            syncPipeEof = true;
        }
    }

    private void closeSyncPipe() {
        closeProcessQuietly(syncPipeIn, syncPipeProc);
        syncPipeIn = null;
        syncPipeProc = null;
    }

    private Process startFfmpegPipeProcess(long seekUs, boolean exporting) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add(FfmpegLocator.ffmpeg());
        cmd.add("-v");
        cmd.add("error");
        cmd.add("-nostdin");
        if (seekUs > 0L) {
            cmd.add("-ss");
            cmd.add(String.format(Locale.US, "%.6f", seekUs / 1_000_000.0));
        }
        if (isVp9) {
            // Force libvpx-vp9 so WebM YUVA420p BlockAdditional alpha planes decode into RGBA
            cmd.add("-c:v");
            cmd.add("libvpx-vp9");
        }
        cmd.add("-i");
        cmd.add(sourceFile.getAbsolutePath());
        cmd.add("-an");
        cmd.add("-sn");
        cmd.add("-dn");

        StringBuilder vf = new StringBuilder();
        vf.append("fps=").append(String.format(Locale.US, "%.6f", streamFps));
        if (width != sourceWidth || height != sourceHeight) {
            vf.append(",scale=").append(width).append(":").append(height)
              .append(":flags=").append(exporting ? "lanczos" : "bilinear");
        }
        cmd.add("-vf");
        cmd.add(vf.toString());
        cmd.add("-f");
        cmd.add("rawvideo");
        cmd.add("-pix_fmt");
        cmd.add(hasAlpha ? "rgba" : "yuv420p");
        cmd.add("pipe:1");

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        return pb.start();
    }

    private static boolean readFully(InputStream in, byte[] dst, int len) {
        if (in == null) return false;
        int off = 0;
        try {
            while (off < len) {
                int n = in.read(dst, off, len - off);
                if (n < 0) {
                    return false;
                }
                off += n;
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static void closeProcessQuietly(InputStream in, Process proc) {
        if (in != null) {
            try { in.close(); } catch (Throwable ignored) {}
        }
        if (proc != null) {
            try { proc.destroyForcibly(); } catch (Throwable ignored) {}
        }
    }

    private void uploadFrameToFbo(RenderState renderState, byte[] data, long ptsUs) {
        ensureGlObjects();
        if (videoFbo == null) return;

        if (hasAlpha) {
            uploadDirectSlice(data, 0, frameBytes);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texRgba);
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
            GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, width, height,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, uploadBuf);
        } else {
            int yBytes = width * height;
            int uvW = Math.max(1, width / 2);
            int uvH = Math.max(1, height / 2);
            int uvBytes = uvW * uvH;

            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);

            uploadDirectSlice(data, 0, yBytes);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texY);
            GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, width, height,
                    GL11.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, uploadBuf);

            uploadDirectSlice(data, yBytes, uvBytes);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texU);
            GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, uvW, uvH,
                    GL11.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, uploadBuf);

            uploadDirectSlice(data, yBytes + uvBytes, uvBytes);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE2);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texV);
            GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, uvW, uvH,
                    GL11.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, uploadBuf);
        }

        if (renderState != null) {
            renderState.bindFrameBuffer(videoFbo, true);
        } else {
            videoFbo.begin();
        }

        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);

        int prog = hasAlpha ? rgbaProgram : yuvProgram;
        GLES20.glUseProgram(prog);
        if (hasAlpha) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texRgba);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTex"), 0);
        } else {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texY);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTexY"), 0);

            GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texU);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTexU"), 1);

            GLES20.glActiveTexture(GLES20.GL_TEXTURE2);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texV);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTexV"), 2);

            GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uBt709"), useBt709 ? 1.0f : 0.0f);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "uFullRange"), useFullRange ? 1.0f : 0.0f);
        }

        int posLoc = GLES20.glGetAttribLocation(prog, "aPos");
        int texLoc = GLES20.glGetAttribLocation(prog, "aTex");

        quadBuffer.position(0);
        GLES20.glEnableVertexAttribArray(posLoc);
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 4 * 4, quadBuffer);

        quadBuffer.position(2);
        GLES20.glEnableVertexAttribArray(texLoc);
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 4 * 4, quadBuffer);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

        GLES20.glDisableVertexAttribArray(posLoc);
        GLES20.glDisableVertexAttribArray(texLoc);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE2);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        GLES20.glUseProgram(0);
        GLES20.glEnable(GLES20.GL_BLEND);

        Texture outTex = videoFbo.getTexture();
        if (outTex != null) {
            outTex.bind();
            GLES20.glTexParameteri(outTex.getTarget(), GLES20.GL_TEXTURE_MIN_FILTER, Texture.LINEAR_MIPMAP_LINEAR);
            GLES20.glTexParameteri(outTex.getTarget(), GLES20.GL_TEXTURE_MAG_FILTER, Texture.LINEAR);
            GLES20.glGenerateMipmap(outTex.getTarget());
            GLES20.glBindTexture(outTex.getTarget(), 0);
        }

        uploadedPtsUs = ptsUs;
        hasUploadedFrame = true;
    }

    private void uploadDirectSlice(byte[] src, int off, int len) {
        if (uploadBuf == null || uploadBuf.capacity() < len) {
            uploadBuf = ByteBuffer.allocateDirect(len).order(ByteOrder.nativeOrder());
        }
        uploadBuf.clear();
        uploadBuf.put(src, off, len);
        uploadBuf.flip();
    }

    private void ensureGlObjects() {
        if (videoFbo == null) {
            videoFbo = VFrameBuffer.createSafe(width, height, Texture.LINEAR_MIPMAP_LINEAR, Texture.CLAMP_TO_EDGE, true);
            if (videoFbo != null && videoFbo.getTexture() != null) {
                videoFbo.getTexture().setFilter(Texture.LINEAR_MIPMAP_LINEAR, Texture.LINEAR);
            }
        }
        if (quadBuffer == null) {
            quadBuffer = ByteBuffer.allocateDirect(QUAD_COORDS.length * 4)
                    .order(ByteOrder.nativeOrder())
                    .asFloatBuffer();
            quadBuffer.put(QUAD_COORDS).position(0);
        }
        if (hasAlpha) {
            if (texRgba == 0) {
                texRgba = createBlankTexture(width, height, GLES20.GL_RGBA);
            }
            if (rgbaProgram == 0) {
                rgbaProgram = createShaderProgram(BLIT_VERT, RGBA_FRAG);
            }
        } else {
            int uvW = Math.max(1, width / 2);
            int uvH = Math.max(1, height / 2);
            if (texY == 0) texY = createBlankTexture(width, height, GL11.GL_LUMINANCE);
            if (texU == 0) texU = createBlankTexture(uvW, uvH, GL11.GL_LUMINANCE);
            if (texV == 0) texV = createBlankTexture(uvW, uvH, GL11.GL_LUMINANCE);
            if (yuvProgram == 0) {
                yuvProgram = createShaderProgram(BLIT_VERT, YUV_FRAG);
            }
        }
    }

    private static int createBlankTexture(int w, int h, int format) {
        int[] ids = new int[1];
        GLES20.glGenTextures(1, ids, 0);
        int id = ids[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, format, w, h, 0, format, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        return id;
    }

    private static int createShaderProgram(String vertSrc, String fragSrc) {
        int vs = compileShader(GLES20.GL_VERTEX_SHADER, vertSrc);
        int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragSrc);
        int prog = GLES20.glCreateProgram();
        GLES20.glAttachShader(prog, vs);
        GLES20.glAttachShader(prog, fs);
        GLES20.glLinkProgram(prog);
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linked, 0);
        if (linked[0] == 0) {
            String err = GLES20.glGetProgramInfoLog(prog);
            GLES20.glDeleteProgram(prog);
            throw new IllegalStateException("VideoFrameDecoder shader link failed: " + err);
        }
        return prog;
    }

    private static int compileShader(int type, String src) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, src);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            String err = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new IllegalStateException("VideoFrameDecoder shader compile failed: " + err);
        }
        return shader;
    }

    private void stopDecodePipeline() {
        closeSyncPipe();
        Thread t;
        synchronized (decodeLock) {
            previewClosed = true;
            t = decodeThread;
            decodeThread = null;
            decodeLock.notifyAll();
        }
        if (t != null) {
            t.interrupt();
            try {
                t.join(250L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void releaseGlTargetsOnly() {
        if (videoFbo != null) {
            try { videoFbo.dispose(); } catch (Throwable ignored) {}
            videoFbo = null;
        }
        int[] delTex = new int[4];
        int cnt = 0;
        if (texY != 0) { delTex[cnt++] = texY; texY = 0; }
        if (texU != 0) { delTex[cnt++] = texU; texU = 0; }
        if (texV != 0) { delTex[cnt++] = texV; texV = 0; }
        if (texRgba != 0) { delTex[cnt++] = texRgba; texRgba = 0; }
        if (cnt > 0) {
            try { GLES20.glDeleteTextures(cnt, delTex, 0); } catch (Throwable ignored) {}
        }
        if (yuvProgram != 0) {
            try { GLES20.glDeleteProgram(yuvProgram); } catch (Throwable ignored) {}
            yuvProgram = 0;
        }
        if (rgbaProgram != 0) {
            try { GLES20.glDeleteProgram(rgbaProgram); } catch (Throwable ignored) {}
            rgbaProgram = 0;
        }
        hasUploadedFrame = false;
        uploadedPtsUs = Long.MIN_VALUE;
    }

    public void release() {
        stopDecodePipeline();
        releaseGlTargetsOnly();
        configured = false;
    }
}
