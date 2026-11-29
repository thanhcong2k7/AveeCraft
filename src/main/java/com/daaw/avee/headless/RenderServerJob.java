package com.daaw.avee.headless;

import com.daaw.avee.editor.GpuBackend;
import java.io.File;
import org.json.JSONException;
import org.json.JSONObject;

public class RenderServerJob {
    public String id;
    public File jobDir;
    public File vizFile;
    public File audioFile;
    public File outputFile;

    public String vizName = "";
    public String audioName = "";
    public String outputName = "export.mp4";
    public boolean deleteSourceVizOnFinish = false;
    public boolean deleteSourceAudioOnFinish = false;

    public int width = 1920;
    public int height = 1080;
    public int fps = 60;
    public float videoBitrateMbps = 18.0f;
    public int videoCodecIndex = 0;
    public int videoCodecProfile = 0;
    public float audioBitrateKbps = 384.0f;
    public int audioChannels = 2;
    public boolean exportAudio = true;
    public boolean forceCompatibleWh = true;
    public boolean highQualityBlur = true;
    public boolean hideAppLogo = false;
    public boolean transparentBackground = false;
    public boolean mutePlayback = true;
    public long startMs = 0L;
    public long endMs = 0L;
    public boolean previewOnly = false;
    public boolean syntheticBeat = false;
    public int presetIndex = 0;
    public GpuBackend.GpuPreference gpuPreference = GpuBackend.GpuPreference.AUTO;

    public volatile String status = "queued";
    public volatile String stage = "queued";
    public volatile int progressValue = 0;
    public volatile int progressMax = 100;
    public volatile int progressPercent = 0;
    public volatile float renderFps = 0f;
    public volatile String activeGpu = "";
    public volatile String activeEncoder = "";
    public volatile String statusText = "Waiting in queue";
    public volatile String error = null;
    public volatile boolean cancelled = false;
    public volatile long createdAtMs = System.currentTimeMillis();
    public volatile long startedAtMs = 0L;
    public volatile long finishedAtMs = 0L;
    public volatile long outputSizeBytes = 0L;

    public JSONObject toJson() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("id", id);
            obj.put("vizName", vizName != null ? vizName : "");
            obj.put("audioName", audioName != null ? audioName : "");
            obj.put("outputName", outputName != null ? outputName : "export.mp4");
            obj.put("width", width);
            obj.put("height", height);
            obj.put("fps", fps);
            obj.put("videoBitrateMbps", (double) videoBitrateMbps);
            obj.put("videoCodecIndex", videoCodecIndex);
            obj.put("videoCodecProfile", videoCodecProfile);
            obj.put("audioBitrateKbps", (double) audioBitrateKbps);
            obj.put("audioChannels", audioChannels);
            obj.put("exportAudio", exportAudio);
            obj.put("forceCompatibleWh", forceCompatibleWh);
            obj.put("highQualityBlur", highQualityBlur);
            obj.put("hideAppLogo", hideAppLogo);
            obj.put("transparentBackground", transparentBackground);
            obj.put("mutePlayback", mutePlayback);
            obj.put("startMs", startMs);
            obj.put("endMs", endMs);
            obj.put("previewOnly", previewOnly);
            obj.put("syntheticBeat", syntheticBeat);
            obj.put("presetIndex", presetIndex);
            obj.put("gpuPreference", gpuPreference != null ? gpuPreference.name() : "AUTO");
            obj.put("status", status);
            obj.put("stage", stage);
            obj.put("progressValue", progressValue);
            obj.put("progressMax", progressMax);
            obj.put("progressPercent", progressPercent);
            obj.put("renderFps", (double) renderFps);
            obj.put("activeGpu", activeGpu != null ? activeGpu : "");
            obj.put("activeEncoder", activeEncoder != null ? activeEncoder : "");
            obj.put("statusText", statusText != null ? statusText : "");
            obj.put("error", error != null ? error : JSONObject.NULL);
            obj.put("cancelled", cancelled);
            obj.put("createdAtMs", createdAtMs);
            obj.put("startedAtMs", startedAtMs);
            obj.put("finishedAtMs", finishedAtMs);
            obj.put("outputSizeBytes", outputSizeBytes);
            if ("completed".equals(status)) {
                obj.put("downloadUrl", "/api/jobs/" + id + "/download");
            }
        } catch (JSONException ignored) {
        }
        return obj;
    }
}
