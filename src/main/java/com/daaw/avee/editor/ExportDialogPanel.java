package com.daaw.avee.editor;

import com.daaw.avee.comp.Visualizer.CustomScene;
import com.daaw.avee.comp.Visualizer.Graphic.RendererCore;
import com.daaw.avee.headless.AveeHeadlessServer;
import imgui.ImGui;
import imgui.flag.ImGuiInputTextFlags;
import imgui.flag.ImGuiSliderFlags;
import imgui.flag.ImGuiTreeNodeFlags;
import imgui.flag.ImGuiWindowFlags;
import imgui.type.ImBoolean;
import imgui.type.ImInt;
import imgui.type.ImString;
import java.awt.Desktop;
import java.io.File;
import java.util.List;
import java.util.Locale;
import org.lwjgl.util.tinyfd.TinyFileDialogs;

/**
 * Non-blocking Export Menu & Render Queue supporting both local hardware-accelerated exports
 * and local/remote HTTP render server endpoints ({@code AveeCraft --server} or Android {@code avee-re-headless}).
 */
public class ExportDialogPanel {
    private boolean open = false;
    private final ExportConfig cfg = new ExportConfig();
    private final RenderEndpointStore endpointStore = new RenderEndpointStore();
    private final RenderQueueManager queueManager = new RenderQueueManager();

    private final ImInt presetCombo = new ImInt(cfg.presetIndex);
    private final ImInt gpuCombo = new ImInt(0);
    private final ImInt codecCombo = new ImInt(0);
    private final ImInt profileCombo = new ImInt(0);
    private final ImString destDirStr = new ImString(cfg.destinationDir, 512);
    private final ImString fileNameStr = new ImString(cfg.filename, 256);
    private final ImInt widthVal = new ImInt(cfg.width);
    private final ImInt heightVal = new ImInt(cfg.height);
    private final ImBoolean compatWhChk = new ImBoolean(cfg.forceCompatibleWH);
    private final ImInt fpsVal = new ImInt(cfg.fps);
    private final float[] bitrateArr = new float[]{cfg.videoBitrateMbps};
    private final ImString bitrateTextBuf = new ImString(String.format(Locale.US, "%.1f", cfg.videoBitrateMbps), 32);
    private final ImBoolean hqBlurChk = new ImBoolean(cfg.highQualityBlur);
    private final ImBoolean hideLogoChk = new ImBoolean(cfg.hideAppLogo);
    private final ImBoolean transparentBgChk = new ImBoolean(cfg.transparentBackground);

    private final ImBoolean exportAudioChk = new ImBoolean(cfg.exportAudio);
    private final ImBoolean stereoChk = new ImBoolean(cfg.audioStereo);
    private final float[] audioBitrateArr = new float[]{cfg.audioBitrateKbps};
    private final ImString audioBitrateTextBuf = new ImString(String.format(Locale.US, "%.0f", cfg.audioBitrateKbps), 32);
    private final float[] startSecArr = new float[]{0f};
    private final ImString startTimeTextBuf = new ImString("0.0", 32);
    private final float[] endSecArr = new float[]{15f};
    private final ImString endTimeTextBuf = new ImString("15.0", 32);

    private final ImInt savedEndpointCombo = new ImInt(0);
    private final ImString endpointNameStr = new ImString("", 128);
    private final ImString endpointUrlStr = new ImString("http://127.0.0.1:8080", 256);
    private final ImString endpointTokenStr = new ImString("", 128);
    private final ImBoolean autoDownloadChk = new ImBoolean(true);
    private final ImInt embeddedServerPortVal = new ImInt(8080);

    private volatile boolean probingConnection = false;
    private volatile boolean connectionOk = false;
    private volatile String connectionStatus = "";
    private volatile AveeHeadlessServer embeddedServer = null;

    private GpuBackend.ProbeResult probeCache;
    private String[] gpuLabels;
    private String formError = "";
    private String formInfo = "";

    public ExportDialogPanel() {
        endpointStore.load();
        syncEndpointStoreToUi();
    }

    private void syncEndpointStoreToUi() {
        endpointStore.ensureDefaults();
        savedEndpointCombo.set(endpointStore.selectedEndpointIndex);
        RenderEndpointStore.EndpointEntry entry = endpointStore.getSelectedEndpoint();
        endpointNameStr.set(entry.name);
        endpointUrlStr.set(entry.url);
        endpointTokenStr.set(entry.token);
        autoDownloadChk.set(endpointStore.autoDownloadCompleted);
        embeddedServerPortVal.set(endpointStore.localServerPort);
    }

    private void saveEndpointStoreQuietly() {
        try {
            endpointStore.save();
        } catch (Exception ignored) {}
    }

    public void prepareForPage(DesktopAudioEngine audio) {
        prepareForPage(audio, false);
    }

    public void prepareForPage(DesktopAudioEngine audio, boolean editorTransparentBg) {
        if (probeCache == null) {
            Thread t = new Thread(() -> {
                GpuBackend.ProbeResult p = GpuBackend.probe();
                probeCache = p;
                gpuLabels = GpuBackend.getUiLabels(p);
            }, "AveeGpuProbe");
            t.setDaemon(true);
            t.start();
        }
        cfg.highQualityBlur = audio != null && audio.isHighQualityBlur();
        hqBlurChk.set(cfg.highQualityBlur);
        transparentBgChk.set(editorTransparentBg);
        if (editorTransparentBg && codecCombo.get() != 2) {
            codecCombo.set(2);
        }
        if (audio != null && audio.hasAudioLoaded()) {
            long durMs = audio.getDurationMs();
            if (durMs > 0) {
                endSecArr[0] = durMs / 1000f;
            }
            String title = audio.getTitle();
            if (title != null && !title.trim().isEmpty()) {
                fileNameStr.set(title.replaceAll("[^a-zA-Z0-9._ -]", "_").trim() + " exported");
            }
        }
        syncSliderTextBuffers();
        formError = "";
    }

    private void syncSliderTextBuffers() {
        bitrateTextBuf.set(String.format(Locale.US, "%.1f", bitrateArr[0]));
        audioBitrateTextBuf.set(String.format(Locale.US, "%.0f", audioBitrateArr[0]));
        startTimeTextBuf.set(String.format(Locale.US, "%.1f", startSecArr[0]));
        endTimeTextBuf.set(String.format(Locale.US, "%.1f", endSecArr[0]));
    }

    public void openDialog(DesktopAudioEngine audio) {
        prepareForPage(audio);
        open = true;
    }

    /**
     * Returns true only when a local render worker is actively using this machine's GPU,
     * so live viewport preview unloads to maximize local encoding throughput.
     */
    public boolean isExporting() {
        return queueManager.hasActiveLocalJob();
    }

    public float getProgressFraction() {
        return queueManager.getOverallProgressFraction();
    }

    public String getSidebarExportLabel() {
        int active = queueManager.getActiveCount();
        if (active > 0) {
            int pct = Math.round(queueManager.getOverallProgressFraction() * 100.0f);
            return "Export " + pct + "% (" + active + ")";
        }
        return "Export";
    }

    public void shutdown() {
        stopEmbeddedServer();
        queueManager.shutdown();
    }

    public void renderEmbeddedPage(CustomScene scene, RendererCore rendererCore, DesktopAudioEngine audio,
                                   int currentPreviewW, int currentPreviewH,
                                   Runnable onBackToVisualizer, Runnable onExportFramePng) {
        if (probeCache != null && gpuLabels == null) {
            gpuLabels = GpuBackend.getUiLabels(probeCache);
        }
        String[] activeGpuLabels = gpuLabels != null ? gpuLabels : new String[]{
                "Auto (Probing GPUs...)",
                "Integrated GPU",
                "External / Dedicated GPU",
                "CPU Software (libx264 / libx265)"
        };

        ImGui.text("Export & Render Queue");
        if (onBackToVisualizer != null) {
            float btnW = 148f;
            ImGui.sameLine(Math.max(200f, ImGui.getWindowContentRegionMaxX() - btnW - 8f));
            if (ImGui.button("Back to Visualizer", btnW, 0f)) {
                onBackToVisualizer.run();
            }
        }
        ImGui.textDisabled("Queue renders on this machine or dispatch jobs to a local/remote AveeCraft --server or Android headless endpoint.");
        ImGui.separator();

        float availW = ImGui.getContentRegionAvailX();
        float availH = Math.max(240f, ImGui.getContentRegionAvailY());
        if (availW >= 900f) {
            float leftW = Math.max(430f, availW * 0.49f);
            if (ImGui.beginChild("##ExportLeftPane", leftW, availH, false)) {
                renderConfigAndEndpointView(scene, rendererCore, audio, activeGpuLabels, currentPreviewW, currentPreviewH, true, onExportFramePng);
            }
            ImGui.endChild();
            ImGui.sameLine();
            if (ImGui.beginChild("##ExportRightPane", 0f, availH, false)) {
                renderQueuePane();
            }
            ImGui.endChild();
        } else {
            renderConfigAndEndpointView(scene, rendererCore, audio, activeGpuLabels, currentPreviewW, currentPreviewH, true, onExportFramePng);
            ImGui.separator();
            renderQueuePane();
        }
    }

    public void render(CustomScene scene, RendererCore rendererCore, DesktopAudioEngine audio,
                       int currentPreviewW, int currentPreviewH) {
        if (!open) return;

        if (probeCache != null && gpuLabels == null) {
            gpuLabels = GpuBackend.getUiLabels(probeCache);
        }
        String[] activeGpuLabels = gpuLabels != null ? gpuLabels : new String[]{
                "Auto (Probing GPUs...)",
                "Integrated GPU",
                "External / Dedicated GPU",
                "CPU Software (libx264 / libx265)"
        };

        ImGui.setNextWindowSize(780f, 680f, imgui.flag.ImGuiCond.FirstUseEver);
        ImBoolean openRef = new ImBoolean(open);
        int flags = ImGuiWindowFlags.NoCollapse;
        if (ImGui.begin("Export & Render Queue##AveeExportModal", openRef, flags)) {
            renderConfigAndEndpointView(scene, rendererCore, audio, activeGpuLabels, currentPreviewW, currentPreviewH, false, null);
            ImGui.separator();
            renderQueuePane();
        }
        ImGui.end();
        if (!openRef.get()) {
            open = false;
        }
    }

    private void renderConfigAndEndpointView(CustomScene scene, RendererCore rendererCore, DesktopAudioEngine audio,
                                             String[] activeGpuLabels, int curW, int curH,
                                             boolean embedded, Runnable onExportFramePng) {
        if (ImGui.collapsingHeader("Render Endpoint & Output", ImGuiTreeNodeFlags.DefaultOpen)) {
            boolean isLocal = endpointStore.targetMode == RenderEndpointStore.TargetMode.LOCAL;
            if (ImGui.radioButton("Local (This Machine)", isLocal)) {
                if (!isLocal) {
                    endpointStore.targetMode = RenderEndpointStore.TargetMode.LOCAL;
                    saveEndpointStoreQuietly();
                }
            }
            ImGui.sameLine();
            if (ImGui.radioButton("Server Endpoint (Local / Remote HTTP)", !isLocal)) {
                if (isLocal) {
                    endpointStore.targetMode = RenderEndpointStore.TargetMode.SERVER;
                    saveEndpointStoreQuietly();
                }
            }

            if (endpointStore.targetMode == RenderEndpointStore.TargetMode.LOCAL) {
                if (ImGui.combo("GPU Engine##exp_gpu", gpuCombo, activeGpuLabels)) {
                    cfg.gpuPreference = GpuBackend.GpuPreference.values()[gpuCombo.get()];
                }
                if (codecCombo.get() != 2 && probeCache != null) {
                    GpuBackend.GpuPreference eff = GpuBackend.resolveEffectiveGpu(cfg.gpuPreference, probeCache);
                    String activeText = eff == GpuBackend.GpuPreference.EXTERNAL
                            ? "Active pipeline: External GL (" + probeCache.externalName + ") + " + (codecCombo.get() == 1 && probeCache.hasNvencHevc ? "hevc_nvenc" : "h264_nvenc")
                            : eff == GpuBackend.GpuPreference.INTEGRATED
                            ? "Active pipeline: Integrated GL (" + probeCache.integratedName + ") + " + (probeCache.hasVaapiH264 ? (codecCombo.get() == 1 && probeCache.hasVaapiHevc ? "hevc_vaapi" : "h264_vaapi") : "libx264")
                            : "Active pipeline: Software CPU (" + (codecCombo.get() == 1 ? "libx265" : "libx264") + ")";
                    ImGui.textDisabled(activeText);
                } else if (codecCombo.get() == 2) {
                    ImGui.textDisabled(transparentBgChk.get()
                            ? "Active pipeline: libvpx-vp9 (yuva420p alpha + Opus WebM)"
                            : "Active pipeline: VP9 (WebM)");
                }
            } else {
                renderServerEndpointConfig();
            }

            ImGui.inputText("Folder##exp_dir", destDirStr);
            ImGui.sameLine();
            if (ImGui.button("Browse...##exp_dir_btn")) {
                String chosen = TinyFileDialogs.tinyfd_selectFolderDialog("Select Export Destination Folder", destDirStr.get());
                if (chosen != null && !chosen.trim().isEmpty()) {
                    destDirStr.set(chosen.trim());
                }
            }
            String fileLabel = (codecCombo.get() == 2 || transparentBgChk.get()) ? "Filename (.webm)##exp_file" : "Filename (.mp4)##exp_file";
            ImGui.inputText(fileLabel, fileNameStr);
        }

        if (ImGui.collapsingHeader("Video Settings (Presets & Codec)", ImGuiTreeNodeFlags.DefaultOpen)) {
            String[] presetNames = new String[ExportConfig.PRESETS.length];
            for (int i = 0; i < ExportConfig.PRESETS.length; i++) presetNames[i] = ExportConfig.PRESETS[i].label;
            if (ImGui.combo("Preset##exp_preset", presetCombo, presetNames)) {
                if (presetCombo.get() > 0) {
                    cfg.applyPreset(presetCombo.get());
                    widthVal.set(cfg.width);
                    heightVal.set(cfg.height);
                    fpsVal.set(cfg.fps);
                    bitrateArr[0] = cfg.videoBitrateMbps;
                    audioBitrateArr[0] = cfg.audioBitrateKbps;
                    stereoChk.set(cfg.audioStereo);
                    profileCombo.set(cfg.videoCodecProfileIdx);
                    syncSliderTextBuffers();
                }
            }
            if (ImGui.button("Match Preview (" + curW + "x" + curH + ")")) {
                widthVal.set(curW);
                heightVal.set(curH);
                presetCombo.set(0);
            }
            if (ImGui.combo("Video Codec##exp_codec", codecCombo, ExportConfig.CODECS)) {
                if (codecCombo.get() != 2 && transparentBgChk.get()) {
                    transparentBgChk.set(false);
                    formInfo = "Transparent background disabled (H.264/HEVC MP4 has no alpha; choose VP9 WebM for transparency).";
                    formError = "";
                }
            }
            ImGui.combo("Codec Profile##exp_prof", profileCombo, ExportConfig.CODEC_PROFILES);

            if (ImGui.checkbox("Transparent Background (YUVA Alpha)", transparentBgChk)) {
                if (transparentBgChk.get() && codecCombo.get() != 2) {
                    codecCombo.set(2);
                    formInfo = "Switched codec to VP9 (WebM) for YUVA420p transparency.";
                    formError = "";
                }
            }
            if (ImGui.isItemHovered()) {
                ImGui.setTooltip("Clears frame alpha to 0 and unpremultiplies RGB for PNG frames and VP9 WebM (yuva420p).\nHide opaque background Image layers to reveal transparency.");
            }

            if (ImGui.inputInt("Width (px)##exp_w", widthVal)) {
                widthVal.set(Math.max(64, Math.min(7680, widthVal.get())));
                presetCombo.set(0);
            }
            if (ImGui.inputInt("Height (px)##exp_h", heightVal)) {
                heightVal.set(Math.max(64, Math.min(4320, heightVal.get())));
                presetCombo.set(0);
            }
            ImGui.checkbox("Force Compatible W/H (multiple of 16)", compatWhChk);
            if (ImGui.inputInt("Frame Rate (FPS)##exp_fps", fpsVal)) {
                fpsVal.set(Math.max(1, Math.min(240, fpsVal.get())));
                presetCombo.set(0);
            }
            if (renderSliderWithTypeBox("Bitrate (Mbps)", "exp_vbr", bitrateArr, bitrateTextBuf,
                    1.0f, 60.0f, 0.5f, 500.0f, "%.1f", false)) {
                presetCombo.set(0);
            }
            ImGui.checkbox("High Quality Blur", hqBlurChk);
            ImGui.sameLine();
            ImGui.checkbox("Hide App Logo", hideLogoChk);
        }

        if (ImGui.collapsingHeader("Audio & Time Range", ImGuiTreeNodeFlags.DefaultOpen)) {
            ImGui.checkbox("Export Audio", exportAudioChk);
            ImGui.sameLine();
            ImGui.checkbox("Stereo", stereoChk);
            renderSliderWithTypeBox("Audio Bitrate (Kbps)", "exp_abr", audioBitrateArr, audioBitrateTextBuf,
                    96.0f, 512.0f, 32.0f, 1024.0f, "%.0f", false);

            boolean hasAudio = audio != null && audio.hasAudioLoaded();
            float maxTrackSec = hasAudio
                    ? Math.max(1f, audio.getDurationMs() / 1000f)
                    : 600f;
            float maxInputSec = hasAudio ? maxTrackSec : 86400f;
            renderSliderWithTypeBox("Start Time (s)", "exp_start", startSecArr, startTimeTextBuf,
                    0f, maxTrackSec, 0f, maxInputSec, "%.1f", true);
            renderSliderWithTypeBox("End Time (s)", "exp_end", endSecArr, endTimeTextBuf,
                    0.5f, maxTrackSec, 0.5f, maxInputSec, "%.1f", true);
            if (endSecArr[0] < startSecArr[0] + 0.5f) {
                endSecArr[0] = startSecArr[0] + 0.5f;
                endTimeTextBuf.set(String.format(Locale.US, "%.1f", endSecArr[0]));
            }
            if (hasAudio) {
                if (ImGui.button("Use Full Song (" + formatSec(maxTrackSec) + ")")) {
                    startSecArr[0] = 0f;
                    endSecArr[0] = maxTrackSec;
                    startTimeTextBuf.set("0.0");
                    endTimeTextBuf.set(String.format(Locale.US, "%.1f", endSecArr[0]));
                }
            } else {
                ImGui.textDisabled("No audio file loaded: will render with synthetic test signal.");
            }
        }

        ImGui.separator();
        if (!formError.isEmpty()) {
            ImGui.textColored(1f, 0.35f, 0.35f, 1f, formError);
        } else if (!formInfo.isEmpty()) {
            ImGui.textColored(0.35f, 0.9f, 1f, 1f, formInfo);
        }

        if (ImGui.button("Enqueue Preview (5s)", 165f, 30f)) {
            enqueueExportJob(true, scene, rendererCore, audio);
        }
        ImGui.sameLine();
        if (ImGui.button("Enqueue Video", 145f, 30f)) {
            enqueueExportJob(false, scene, rendererCore, audio);
        }
        if (onExportFramePng != null) {
            ImGui.sameLine();
            if (ImGui.button("Export Frame (PNG)...", 165f, 30f)) {
                onExportFramePng.run();
            }
        }
        if (!embedded) {
            ImGui.sameLine();
            if (ImGui.button("Close", 90f, 30f)) {
                open = false;
            }
        }
    }

    private void renderServerEndpointConfig() {
        int count = endpointStore.endpoints.size();
        String[] labels = new String[count];
        for (int i = 0; i < count; i++) {
            RenderEndpointStore.EndpointEntry e = endpointStore.endpoints.get(i);
            labels[i] = e.name + " (" + e.url + ")";
        }
        if (ImGui.combo("Saved Endpoint##exp_saved_ep", savedEndpointCombo, labels)) {
            endpointStore.selectedEndpointIndex = savedEndpointCombo.get();
            syncEndpointStoreToUi();
            connectionStatus = "";
            saveEndpointStoreQuietly();
        }
        ImGui.sameLine();
        if (ImGui.button("Save##exp_ep_save")) {
            endpointStore.upsertEndpoint(endpointNameStr.get(), endpointUrlStr.get(), endpointTokenStr.get());
            syncEndpointStoreToUi();
            saveEndpointStoreQuietly();
            formInfo = "Saved endpoint: " + endpointUrlStr.get();
            formError = "";
        }
        ImGui.sameLine();
        boolean canRemove = endpointStore.endpoints.size() > 1;
        if (!canRemove) ImGui.beginDisabled();
        if (ImGui.button("Remove##exp_ep_rm")) {
            endpointStore.removeSelectedEndpoint();
            syncEndpointStoreToUi();
            connectionStatus = "";
            saveEndpointStoreQuietly();
        }
        if (!canRemove) ImGui.endDisabled();

        ImGui.inputText("Label##exp_ep_name", endpointNameStr);
        ImGui.inputText("Server URL##exp_ep_url", endpointUrlStr);
        ImGui.inputText("Auth Token##exp_ep_tok", endpointTokenStr, ImGuiInputTextFlags.Password);

        if (ImGui.button(probingConnection ? "Testing..." : "Test Connection##exp_ep_test")) {
            if (!probingConnection) {
                testEndpointConnection(endpointUrlStr.get(), endpointTokenStr.get());
            }
        }
        ImGui.sameLine();
        if (ImGui.checkbox("Auto-download MP4 to Folder##exp_ep_autodl", autoDownloadChk)) {
            endpointStore.autoDownloadCompleted = autoDownloadChk.get();
            saveEndpointStoreQuietly();
        }

        if (!connectionStatus.isEmpty()) {
            if (connectionOk) {
                ImGui.textColored(0.35f, 1f, 0.5f, 1f, connectionStatus);
            } else {
                ImGui.textColored(1f, 0.4f, 0.35f, 1f, connectionStatus);
            }
        }

        AveeHeadlessServer srv = embeddedServer;
        boolean srvRunning = srv != null && srv.isRunning();
        if (!srvRunning) {
            ImGui.setNextItemWidth(95f);
            if (ImGui.inputInt("Local Port##exp_local_srv_port", embeddedServerPortVal)) {
                int clamped = Math.max(1024, Math.min(65535, embeddedServerPortVal.get()));
                embeddedServerPortVal.set(clamped);
                endpointStore.localServerPort = clamped;
                saveEndpointStoreQuietly();
            }
            ImGui.sameLine();
            if (ImGui.button("Start Built-in Server##exp_srv_start")) {
                startEmbeddedServer();
            }
        } else {
            int p = srv.getBoundPort();
            ImGui.textColored(0.4f, 0.9f, 1f, 1f, "Built-in HTTP server running on port " + p);
            ImGui.sameLine();
            if (ImGui.button("Use 127.0.0.1:" + p)) {
                String u = "http://127.0.0.1:" + p;
                endpointUrlStr.set(u);
                endpointNameStr.set("Built-in Local Server (" + p + ")");
                endpointTokenStr.set("");
            }
            ImGui.sameLine();
            if (ImGui.button("Stop Server##exp_srv_stop")) {
                stopEmbeddedServer();
            }
        }
    }

    private void renderQueuePane() {
        List<RenderQueueManager.QueueItem> snapshot = queueManager.getItemsSnapshot();
        int active = queueManager.getActiveCount();
        ImGui.text(String.format(Locale.US, "Render Queue (%d active / %d total)", active, snapshot.size()));

        boolean paused = queueManager.isPaused();
        if (ImGui.button(paused ? "Resume Queue" : "Pause Queue")) {
            queueManager.setPaused(!paused);
        }
        ImGui.sameLine();
        if (ImGui.button("Clear Finished")) {
            queueManager.clearFinished();
        }
        ImGui.sameLine();
        boolean anyActive = active > 0;
        if (!anyActive) ImGui.beginDisabled();
        if (ImGui.button("Cancel All")) {
            queueManager.cancelAll();
        }
        if (!anyActive) ImGui.endDisabled();

        ImGui.separator();

        if (snapshot.isEmpty()) {
            ImGui.textDisabled("No jobs queued yet.");
            ImGui.textDisabled("Configure settings on the left and click 'Enqueue Video' or 'Enqueue Preview (5s)'.");
            return;
        }

        float listH = Math.max(180f, ImGui.getContentRegionAvailY());
        if (ImGui.beginChild("##RenderQueueList", 0f, listH, true)) {
            for (int i = snapshot.size() - 1; i >= 0; i--) {
                renderQueueItemCard(snapshot.get(i));
            }
        }
        ImGui.endChild();
    }

    private void renderQueueItemCard(RenderQueueManager.QueueItem item) {
        ImGui.pushID(item.id);
        String outName = item.localOutputFile != null ? item.localOutputFile.getName() : "export.mp4";
        String targetBadge = item.targetMode == RenderEndpointStore.TargetMode.LOCAL
                ? "[Local]"
                : ("[Server: " + shortenUrl(item.serverUrl) + "]");
        int cIdx = Math.max(0, Math.min(ExportConfig.CODECS.length - 1, item.config.videoCodecIdx));
        String spec = item.config.normalizedWidth() + "x" + item.config.normalizedHeight()
                + " @" + item.config.fps + "fps  " + ExportConfig.CODECS[cIdx]
                + (item.config.transparentBackground ? " [Alpha]" : "");

        ImGui.text(outName + "  " + targetBadge);
        ImGui.textDisabled(spec);

        float r = 0.7f, g = 0.75f, b = 0.8f;
        switch (item.state) {
            case QUEUED:
            case REMOTE_QUEUED: r = 0.72f; g = 0.78f; b = 0.86f; break;
            case UPLOADING:
            case DOWNLOADING: r = 0.30f; g = 0.88f; b = 1.0f; break;
            case RENDERING: r = 1.0f; g = 0.78f; b = 0.25f; break;
            case COMPLETED: r = 0.35f; g = 0.96f; b = 0.45f; break;
            case FAILED: r = 1.0f; g = 0.35f; b = 0.35f; break;
            case CANCELLED: r = 0.62f; g = 0.62f; b = 0.62f; break;
        }
        ImGui.textColored(r, g, b, 1f, item.state.name() + " - " + item.statusText);

        if (item.state == RenderQueueManager.ItemState.RENDERING
                || item.state == RenderQueueManager.ItemState.UPLOADING
                || item.state == RenderQueueManager.ItemState.DOWNLOADING
                || item.state == RenderQueueManager.ItemState.COMPLETED) {
            String overlay;
            if (item.state == RenderQueueManager.ItemState.UPLOADING && item.uploadTotalBytes > 0) {
                float uf = Math.min(1f, (float) item.uploadedBytes / Math.max(1L, item.uploadTotalBytes));
                overlay = String.format(Locale.US, "Upload %.0f%%", uf * 100f);
                ImGui.progressBar(uf, -1f, 18f, overlay);
            } else if (item.state == RenderQueueManager.ItemState.DOWNLOADING) {
                float df = item.downloadTotalBytes > 0
                        ? Math.min(1f, (float) item.downloadedBytes / Math.max(1L, item.downloadTotalBytes))
                        : 0f;
                overlay = item.downloadTotalBytes > 0 ? String.format(Locale.US, "Download %.0f%%", df * 100f) : "Downloading...";
                ImGui.progressBar(df, -1f, 18f, overlay);
            } else {
                float frac = Math.max(0f, Math.min(1f, item.progressFraction));
                overlay = String.format(Locale.US, "%d / %d (%.0f%%)", item.progressCur, Math.max(1, item.progressTotal), frac * 100f);
                ImGui.progressBar(frac, -1f, 18f, overlay);
            }
        }

        if (!item.activeGpu.isEmpty() || !item.activeEncoder.isEmpty() || item.renderFps > 0f) {
            StringBuilder meta = new StringBuilder();
            if (!item.activeEncoder.isEmpty()) meta.append(item.activeEncoder);
            if (!item.activeGpu.isEmpty()) {
                if (meta.length() > 0) meta.append(" | ");
                meta.append(item.activeGpu);
            }
            if (item.renderFps > 0f) {
                if (meta.length() > 0) meta.append(" | ");
                meta.append(String.format(Locale.US, "%.1f fps", item.renderFps));
            }
            if (item.startedAtMs > 0L) {
                long endT = item.finishedAtMs > 0L ? item.finishedAtMs : System.currentTimeMillis();
                meta.append(String.format(Locale.US, " | %.1fs", Math.max(0.0, (endT - item.startedAtMs) / 1000.0)));
            }
            ImGui.textDisabled(meta.toString());
        }

        if (item.error != null && !item.error.isEmpty()) {
            ImGui.textColored(1f, 0.35f, 0.35f, 1f, "Error: " + item.error);
        } else if (item.state == RenderQueueManager.ItemState.COMPLETED && item.localOutputFile != null && item.localOutputFile.isFile()) {
            ImGui.textDisabled(item.localOutputFile.getAbsolutePath());
        }

        boolean needSameLine = false;
        if (item.isActiveWork()) {
            if (ImGui.button("Cancel")) {
                queueManager.cancelItem(item.id);
            }
            needSameLine = true;
        }
        if (item.state == RenderQueueManager.ItemState.FAILED || item.state == RenderQueueManager.ItemState.CANCELLED) {
            if (needSameLine) ImGui.sameLine();
            if (ImGui.button("Retry")) {
                queueManager.retryItem(item.id);
            }
            needSameLine = true;
        }
        if (item.targetMode == RenderEndpointStore.TargetMode.SERVER
                && item.state == RenderQueueManager.ItemState.COMPLETED
                && !item.remoteDownloaded
                && !item.remoteJobId.isEmpty()) {
            if (needSameLine) ImGui.sameLine();
            if (ImGui.button("Download Video")) {
                queueManager.downloadRemoteItem(item.id);
            }
            needSameLine = true;
        }
        if (item.state == RenderQueueManager.ItemState.COMPLETED
                && item.localOutputFile != null
                && item.localOutputFile.exists()
                && item.localOutputFile.getParentFile() != null) {
            if (needSameLine) ImGui.sameLine();
            if (ImGui.button("Open Folder")) {
                openFolder(item.localOutputFile.getParentFile());
            }
            needSameLine = true;
        }
        if (item.isTerminal()) {
            if (needSameLine) ImGui.sameLine();
            if (ImGui.button("Remove")) {
                queueManager.removeItem(item.id);
            }
        }

        ImGui.separator();
        ImGui.popID();
    }

    private void enqueueExportJob(boolean previewOnly, CustomScene scene, RendererCore rendererCore, DesktopAudioEngine audio) {
        if (scene == null) {
            formError = "No visualizer scene loaded.";
            return;
        }
        syncUiToConfig(previewOnly, audio);
        RenderEndpointStore.TargetMode mode = endpointStore.targetMode;
        String url = endpointUrlStr.get().trim();
        String tok = endpointTokenStr.get();
        boolean autoDl = autoDownloadChk.get();
        if (mode == RenderEndpointStore.TargetMode.SERVER) {
            String norm = RenderEndpointStore.normalizeBaseUrl(url);
            if (norm.isEmpty()) {
                formError = "Please enter a valid Server URL (e.g. http://127.0.0.1:8080).";
                return;
            }
            url = norm;
            endpointStore.upsertEndpoint(endpointNameStr.get(), url, tok);
            endpointStore.autoDownloadCompleted = autoDl;
            saveEndpointStoreQuietly();
        }

        try {
            RenderQueueManager.QueueItem item = queueManager.enqueue(
                    scene, rendererCore, cfg, mode, url, tok, autoDl);
            formError = "";
            formInfo = "Enqueued " + (item.localOutputFile != null ? item.localOutputFile.getName() : item.id)
                    + (mode == RenderEndpointStore.TargetMode.LOCAL ? " (Local)" : (" (" + shortenUrl(url) + ")"));
        } catch (Exception e) {
            formError = "Failed to enqueue export: " + e.getMessage();
            e.printStackTrace();
        }
    }

    private void testEndpointConnection(String rawUrl, String token) {
        probingConnection = true;
        connectionOk = false;
        connectionStatus = "Connecting...";
        Thread t = new Thread(() -> {
            try {
                RemoteRenderClient.ServerInfo info = RemoteRenderClient.fetchServerInfo(rawUrl, token);
                connectionOk = true;
                connectionStatus = String.format(Locale.US, "Connected: %s | %s | Queue: %d",
                        info.app, info.device.isEmpty() ? ("port " + info.port) : info.device, info.queueLength);
            } catch (Exception e) {
                connectionOk = false;
                connectionStatus = "Connection failed: " + e.getMessage();
            } finally {
                probingConnection = false;
            }
        }, "AveeEndpointProbe");
        t.setDaemon(true);
        t.start();
    }

    private void startEmbeddedServer() {
        stopEmbeddedServer();
        int port = Math.max(1024, Math.min(65535, embeddedServerPortVal.get()));
        try {
            AveeHeadlessServer srv = new AveeHeadlessServer(
                    AveeHeadlessServer.DEFAULT_HOST, port,
                    AveeHeadlessServer.defaultJobsDir(),
                    cfg.gpuPreference, "");
            srv.start();
            embeddedServer = srv;
            endpointStore.localServerPort = srv.getBoundPort();
            saveEndpointStoreQuietly();
            connectionOk = true;
            connectionStatus = "Built-in server started at http://127.0.0.1:" + srv.getBoundPort();
        } catch (Exception e) {
            connectionOk = false;
            connectionStatus = "Failed to start local server: " + e.getMessage();
        }
    }

    private void stopEmbeddedServer() {
        AveeHeadlessServer srv = embeddedServer;
        embeddedServer = null;
        if (srv != null) {
            srv.close();
        }
    }

    private void syncUiToConfig(boolean previewOnly, DesktopAudioEngine audio) {
        cfg.gpuPreference = GpuBackend.GpuPreference.values()[gpuCombo.get()];
        cfg.destinationDir = destDirStr.get().trim();
        cfg.filename = fileNameStr.get().trim();
        cfg.videoCodecIdx = codecCombo.get();
        cfg.videoCodecProfileIdx = profileCombo.get();
        cfg.width = widthVal.get();
        cfg.height = heightVal.get();
        cfg.forceCompatibleWH = compatWhChk.get();
        cfg.fps = fpsVal.get();
        cfg.videoBitrateMbps = bitrateArr[0];
        cfg.highQualityBlur = hqBlurChk.get();
        cfg.hideAppLogo = hideLogoChk.get();
        cfg.transparentBackground = transparentBgChk.get();
        if (cfg.transparentBackground && cfg.videoCodecIdx != 2) {
            cfg.videoCodecIdx = 2;
        }
        cfg.exportAudio = exportAudioChk.get();
        cfg.audioStereo = stereoChk.get();
        cfg.audioBitrateKbps = audioBitrateArr[0];
        cfg.startMs = Math.round(startSecArr[0] * 1000.0);
        cfg.endMs = Math.round(endSecArr[0] * 1000.0);
        cfg.previewOnly = previewOnly;
        cfg.audioPath = (audio != null && audio.getAudioFile() != null) ? audio.getAudioFile().getAbsolutePath() : "";
        cfg.syntheticBeat = audio == null || audio.isSyntheticBeat();
    }

    private static String shortenUrl(String url) {
        if (url == null) return "";
        String s = url.replaceFirst("^https?://", "");
        return s.length() > 32 ? s.substring(0, 32) + "..." : s;
    }

    private static void openFolder(File dir) {
        if (dir == null || !dir.isDirectory()) return;
        Thread t = new Thread(() -> {
            try {
                if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
                    Desktop.getDesktop().open(dir);
                    return;
                }
            } catch (Throwable ignored) {}
            try {
                String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
                if (os.contains("win")) {
                    new ProcessBuilder("explorer", dir.getAbsolutePath()).start();
                } else if (os.contains("mac")) {
                    new ProcessBuilder("open", dir.getAbsolutePath()).start();
                } else {
                    new ProcessBuilder("xdg-open", dir.getAbsolutePath()).start();
                }
            } catch (Throwable ignored) {}
        }, "AveeOpenFolder");
        t.setDaemon(true);
        t.start();
    }

    private static String formatSec(float sec) {
        int s = Math.max(0, Math.round(sec));
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    private boolean renderSliderWithTypeBox(String label, String idSuffix, float[] valArr, ImString textBuf,
                                            float sliderMin, float sliderMax, float inputMin, float inputMax,
                                            String sliderFmt, boolean allowTimeFormat) {
        boolean changed = false;
        float itemW = ImGui.calcItemWidth();
        float inputW = 84.0f;
        float spacing = ImGui.getStyle().getItemInnerSpacingX();
        float sliderW = Math.max(80.0f, itemW - inputW - spacing);

        ImGui.setNextItemWidth(sliderW);
        boolean slChanged = ImGui.sliderFloat("##sl_" + idSuffix, valArr, sliderMin, sliderMax,
                sliderFmt, ImGuiSliderFlags.NoInput);
        if (slChanged) {
            textBuf.set(String.format(Locale.US, sliderFmt, valArr[0]));
            changed = true;
        }

        ImGui.sameLine(0.0f, spacing);
        ImGui.setNextItemWidth(inputW);
        int flags = ImGuiInputTextFlags.EnterReturnsTrue | ImGuiInputTextFlags.AutoSelectAll;
        boolean entered = ImGui.inputText("##txt_" + idSuffix, textBuf, flags);
        boolean active = ImGui.isItemActive();
        boolean deactivated = ImGui.isItemDeactivatedAfterEdit();

        if ((active && !slChanged) || entered || deactivated) {
            Float parsed = parseExportNumericOrTime(textBuf.get(), allowTimeFormat);
            if (parsed != null) {
                float clamped = Math.max(inputMin, Math.min(inputMax, parsed.floatValue()));
                if (Float.compare(clamped, valArr[0]) != 0) {
                    valArr[0] = clamped;
                    changed = true;
                }
            }
            if (entered || deactivated) {
                textBuf.set(String.format(Locale.US, sliderFmt, valArr[0]));
            }
        } else if (!active) {
            String expected = String.format(Locale.US, sliderFmt, valArr[0]);
            if (!expected.equals(textBuf.get())) {
                textBuf.set(expected);
            }
        }

        ImGui.sameLine(0.0f, spacing);
        ImGui.alignTextToFramePadding();
        ImGui.textUnformatted(label);
        return changed;
    }

    static Float parseExportNumericOrTime(String text, boolean allowTimeFormat) {
        if (text == null) return null;
        String s = text.trim();
        if (s.isEmpty()) return null;
        if (allowTimeFormat && s.contains(":")) {
            String[] parts = s.split(":", -1);
            if (parts.length == 2 || parts.length == 3) {
                try {
                    double total = 0.0;
                    for (int i = 0; i < parts.length; i++) {
                        String p = parts[i].trim().replace(',', '.');
                        if (p.isEmpty()) return null;
                        double v = Double.parseDouble(p);
                        if (v < 0.0 || Double.isNaN(v) || Double.isInfinite(v)) return null;
                        total = total * 60.0 + v;
                    }
                    return (float) total;
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
            return null;
        }
        if (allowTimeFormat && (s.endsWith("s") || s.endsWith("S"))) {
            s = s.substring(0, s.length() - 1).trim();
        }
        s = s.replace(',', '.');
        try {
            float v = Float.parseFloat(s);
            return (Float.isNaN(v) || Float.isInfinite(v)) ? null : v;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
