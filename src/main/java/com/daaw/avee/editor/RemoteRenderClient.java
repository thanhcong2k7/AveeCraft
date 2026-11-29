package com.daaw.avee.editor;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.LongConsumer;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Pure {@code java.net.HttpURLConnection} client compatible with both
 * {@code AveeCraft --server} and Android {@code avee-re-headless} endpoints.
 */
public final class RemoteRenderClient {

    private RemoteRenderClient() {}

    public static final class HttpStatusException extends IOException {
        public final int statusCode;

        public HttpStatusException(int statusCode, String message) {
            super(message);
            this.statusCode = statusCode;
        }
    }

    public static final class CodecInfo {
        public final int index;
        public final String name;
        public final String mime;

        public CodecInfo(int index, String name, String mime) {
            this.index = index;
            this.name = name != null ? name : "";
            this.mime = mime != null ? mime : "";
        }
    }

    public static final class ServerInfo {
        public String app = "";
        public String platform = "";
        public String version = "";
        public String device = "";
        public int port = 0;
        public int queueLength = 0;
        public int defaultCodecIndex = 0;
        public final List<CodecInfo> codecs = new ArrayList<>();
        public final List<String> profiles = new ArrayList<>();
    }

    public static final class RemoteJobSnapshot {
        public String id = "";
        public String status = "queued";
        public String stage = "queued";
        public int progressValue = 0;
        public int progressMax = 100;
        public int progressPercent = 0;
        public float renderFps = 0f;
        public String activeGpu = "";
        public String activeEncoder = "";
        public String statusText = "";
        public String error = "";
        public String outputName = "export.mp4";
        public long outputSizeBytes = 0L;
        public String downloadUrl = "";

        public static RemoteJobSnapshot fromJson(JSONObject obj) {
            RemoteJobSnapshot s = new RemoteJobSnapshot();
            s.id = obj.optString("id", "");
            s.status = obj.optString("status", "queued");
            s.stage = obj.optString("stage", s.status);
            s.progressValue = obj.optInt("progressValue", 0);
            s.progressMax = Math.max(1, obj.optInt("progressMax", 100));
            s.progressPercent = obj.optInt("progressPercent", 0);
            s.renderFps = (float) obj.optDouble("renderFps", 0.0);
            s.activeGpu = obj.optString("activeGpu", "");
            s.activeEncoder = obj.optString("activeEncoder", "");
            s.statusText = obj.optString("statusText", "");
            s.error = obj.isNull("error") ? "" : obj.optString("error", "");
            s.outputName = obj.optString("outputName", "export.mp4");
            s.outputSizeBytes = obj.optLong("outputSizeBytes", 0L);
            s.downloadUrl = obj.optString("downloadUrl", "");
            return s;
        }
    }

    public static ServerInfo fetchServerInfo(String baseUrl, String token) throws IOException {
        JSONObject obj = requestJson("GET", normalizeUrl(baseUrl) + "/api/info", token, 5000, 8000);
        ServerInfo info = new ServerInfo();
        info.app = obj.optString("app", "Headless Render Server");
        info.platform = obj.optString("platform", "");
        info.version = obj.optString("version", "");
        info.device = obj.optString("device", "");
        info.port = obj.optInt("port", 0);
        info.queueLength = obj.optInt("queueLength", 0);
        info.defaultCodecIndex = obj.optInt("defaultCodecIndex", 0);

        JSONArray codecArr = obj.optJSONArray("codecs");
        if (codecArr != null) {
            for (int i = 0; i < codecArr.length(); i++) {
                JSONObject c = codecArr.optJSONObject(i);
                if (c != null) {
                    info.codecs.add(new CodecInfo(
                            c.optInt("index", i),
                            c.optString("name", ""),
                            c.optString("mime", "")));
                }
            }
        }
        JSONArray profArr = obj.optJSONArray("profiles");
        if (profArr != null) {
            for (int i = 0; i < profArr.length(); i++) {
                info.profiles.add(profArr.optString(i, ""));
            }
        }
        return info;
    }

    public static int resolveRemoteCodecIndex(int desiredCodecIdx, ServerInfo optionalInfo) {
        if (optionalInfo == null || optionalInfo.codecs.isEmpty()) {
            return desiredCodecIdx;
        }
        String targetMime = desiredCodecIdx == 2 ? "vp9" : (desiredCodecIdx == 1 ? "hevc" : "avc");
        for (CodecInfo c : optionalInfo.codecs) {
            String mimeLower = c.mime.toLowerCase(Locale.US);
            String nameLower = c.name.toLowerCase(Locale.US);
            if (mimeLower.contains(targetMime)
                    || (desiredCodecIdx == 2 ? nameLower.contains("vp9")
                    : (desiredCodecIdx == 1 ? nameLower.contains("hevc") : nameLower.contains("264")))) {
                return c.index;
            }
        }
        return -1;
    }

    public static RemoteJobSnapshot submitJob(String baseUrl, String token, File vizFile, File audioFile,
                                              ExportConfig cfg, ServerInfo optionalInfo,
                                              LongConsumer onBytesUploaded) throws IOException {
        if (vizFile == null || !vizFile.isFile()) {
            throw new IOException("Template .viz file missing for remote job");
        }
        File tempSilentWav = null;
        File effectiveAudio = (audioFile != null && audioFile.isFile()) ? audioFile : null;
        boolean synthetic = cfg.syntheticBeat || effectiveAudio == null;
        if (effectiveAudio == null) {
            long durMs = Math.max(1000L, cfg.endMs - cfg.startMs);
            if (cfg.previewOnly) durMs = Math.min(durMs, 5000L);
            tempSilentWav = createSilentWavFile(durMs);
            effectiveAudio = tempSilentWav;
        }

        try {
            long startMs = Math.max(0L, cfg.startMs);
            long endMs = cfg.endMs;
            if (cfg.previewOnly && (endMs <= startMs || endMs - startMs > 5000L)) {
                endMs = startMs + 5000L;
            }
            int remoteCodecIdx = resolveRemoteCodecIndex(cfg.videoCodecIdx, optionalInfo);

            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("width", String.valueOf(cfg.normalizedWidth()));
            fields.put("height", String.valueOf(cfg.normalizedHeight()));
            fields.put("fps", String.valueOf(Math.max(1, cfg.fps)));
            fields.put("videoBitrateMbps", String.format(Locale.US, "%.2f", cfg.videoBitrateMbps));
            fields.put("videoCodecIndex", String.valueOf(remoteCodecIdx));
            fields.put("videoCodecProfile", String.valueOf(cfg.videoCodecProfileIdx));
            fields.put("audioBitrateKbps", String.format(Locale.US, "%.0f", cfg.audioBitrateKbps));
            fields.put("audioChannels", cfg.audioStereo ? "2" : "1");
            fields.put("exportAudio", String.valueOf(cfg.exportAudio && !synthetic));
            fields.put("forceCompatibleWh", String.valueOf(cfg.forceCompatibleWH));
            fields.put("highQualityBlur", String.valueOf(cfg.highQualityBlur));
            fields.put("hideAppLogo", String.valueOf(cfg.hideAppLogo));
            fields.put("transparentBackground", String.valueOf(cfg.transparentBackground));
            fields.put("mutePlayback", "true");
            fields.put("startMs", String.valueOf(startMs));
            fields.put("endMs", String.valueOf(endMs));
            fields.put("previewOnly", String.valueOf(cfg.previewOnly));
            fields.put("syntheticBeat", String.valueOf(synthetic));
            fields.put("gpuPreference", cfg.gpuPreference != null ? cfg.gpuPreference.name() : "AUTO");
            if (cfg.filename != null && !cfg.filename.trim().isEmpty()) {
                String outName = cfg.resolvedOutputFile().getName();
                fields.put("filename", outName);
            }

            String boundary = "----AveeCraftBoundary" + UUID.randomUUID().toString().replace("-", "");
            StringBuilder textBuilder = new StringBuilder();
            for (Map.Entry<String, String> e : fields.entrySet()) {
                textBuilder.append("--").append(boundary).append("\r\n");
                textBuilder.append("Content-Disposition: form-data; name=\"").append(e.getKey()).append("\"\r\n\r\n");
                textBuilder.append(e.getValue()).append("\r\n");
            }
            byte[] textBytes = textBuilder.toString().getBytes(StandardCharsets.UTF_8);

            byte[] vizHeader = filePartHeader(boundary, "viz", vizFile.getName(), "application/zip");
            byte[] audioHeader = filePartHeader(boundary, "audio", effectiveAudio.getName(), "application/octet-stream");
            byte[] crlf = "\r\n".getBytes(StandardCharsets.ISO_8859_1);
            byte[] closingBoundary = ("--" + boundary + "--\r\n").getBytes(StandardCharsets.ISO_8859_1);

            long totalLength = textBytes.length
                    + vizHeader.length + vizFile.length() + crlf.length
                    + audioHeader.length + effectiveAudio.length() + crlf.length
                    + closingBoundary.length;

            HttpURLConnection conn = openConnection("POST", normalizeUrl(baseUrl) + "/api/jobs", token, 10000, 120000);
            try {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
                conn.setFixedLengthStreamingMode(totalLength);

                long uploaded = 0L;
                try (OutputStream os = new BufferedOutputStream(conn.getOutputStream(), 65536)) {
                    os.write(textBytes);
                    uploaded += textBytes.length;

                    os.write(vizHeader);
                    uploaded += vizHeader.length;
                    uploaded = streamFileTo(vizFile, os, uploaded, onBytesUploaded);
                    os.write(crlf);
                    uploaded += crlf.length;

                    os.write(audioHeader);
                    uploaded += audioHeader.length;
                    uploaded = streamFileTo(effectiveAudio, os, uploaded, onBytesUploaded);
                    os.write(crlf);
                    uploaded += crlf.length;

                    os.write(closingBoundary);
                    uploaded += closingBoundary.length;
                    os.flush();
                    if (onBytesUploaded != null) onBytesUploaded.accept(uploaded);
                }

                JSONObject resp = readJsonResponse(conn);
                return RemoteJobSnapshot.fromJson(resp);
            } finally {
                conn.disconnect();
            }
        } finally {
            if (tempSilentWav != null && tempSilentWav.exists()) {
                tempSilentWav.delete();
            }
        }
    }

    public static RemoteJobSnapshot getJob(String baseUrl, String token, String jobId) throws IOException {
        try {
            JSONObject obj = requestJson("GET", normalizeUrl(baseUrl) + "/api/jobs/" + encodeSeg(jobId), token, 5000, 10000);
            return RemoteJobSnapshot.fromJson(obj);
        } catch (HttpStatusException hse) {
            if (hse.statusCode == 404) {
                return null;
            }
            throw hse;
        }
    }

    public static boolean cancelJob(String baseUrl, String token, String jobId) throws IOException {
        try {
            requestJson("POST", normalizeUrl(baseUrl) + "/api/jobs/" + encodeSeg(jobId) + "/cancel", token, 5000, 10000);
            return true;
        } catch (HttpStatusException hse) {
            if (hse.statusCode == 404) return false;
            throw hse;
        }
    }

    public static boolean deleteJob(String baseUrl, String token, String jobId) throws IOException {
        try {
            requestJson("DELETE", normalizeUrl(baseUrl) + "/api/jobs/" + encodeSeg(jobId), token, 5000, 10000);
            return true;
        } catch (HttpStatusException hse) {
            if (hse.statusCode == 404) return false;
            throw hse;
        }
    }

    public static void downloadJobOutput(String baseUrl, String token, String jobId, File targetFile,
                                         BiConsumer<Long, Long> onProgress) throws IOException {
        if (targetFile == null) {
            throw new IOException("Target file is null");
        }
        File parent = targetFile.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        File partFile = new File(targetFile.getParentFile(), targetFile.getName() + ".part_" + System.nanoTime());

        HttpURLConnection conn = openConnection("GET",
                normalizeUrl(baseUrl) + "/api/jobs/" + encodeSeg(jobId) + "/download",
                token, 10000, 120000);
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new HttpStatusException(code, readErrorMessage(conn, code));
            }
            long expectedTotal = conn.getContentLengthLong();
            long downloaded = 0L;
            byte[] buf = new byte[65536];
            try (InputStream is = new BufferedInputStream(conn.getInputStream(), 65536);
                 OutputStream os = new BufferedOutputStream(new FileOutputStream(partFile), 65536)) {
                int n;
                while ((n = is.read(buf)) > 0) {
                    os.write(buf, 0, n);
                    downloaded += n;
                    if (onProgress != null) {
                        onProgress.accept(downloaded, expectedTotal);
                    }
                }
                os.flush();
            }
            if (!partFile.exists() || partFile.length() == 0L) {
                throw new IOException("Downloaded MP4 file is empty");
            }
            Files.move(partFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            if (partFile.exists()) partFile.delete();
            throw e;
        } finally {
            conn.disconnect();
        }
    }

    static File createSilentWavFile(long durationMs) throws IOException {
        long clampedMs = Math.max(500L, Math.min(300_000L, durationMs));
        int sampleRate = 8000;
        int channels = 1;
        int bitsPerSample = 16;
        int numSamples = (int) Math.max(1, (sampleRate * clampedMs) / 1000L);
        int dataBytes = numSamples * channels * (bitsPerSample / 8);

        File wav = File.createTempFile("avee_silent_", ".wav");
        wav.deleteOnExit();
        byte[] hdr = new byte[44];
        writeAscii(hdr, 0, "RIFF");
        writeLeInt(hdr, 4, 36 + dataBytes);
        writeAscii(hdr, 8, "WAVE");
        writeAscii(hdr, 12, "fmt ");
        writeLeInt(hdr, 16, 16);
        writeLeShort(hdr, 20, 1);
        writeLeShort(hdr, 22, channels);
        writeLeInt(hdr, 24, sampleRate);
        writeLeInt(hdr, 28, sampleRate * channels * (bitsPerSample / 8));
        writeLeShort(hdr, 32, channels * (bitsPerSample / 8));
        writeLeShort(hdr, 34, bitsPerSample);
        writeAscii(hdr, 36, "data");
        writeLeInt(hdr, 40, dataBytes);

        try (OutputStream os = new BufferedOutputStream(new FileOutputStream(wav), 65536)) {
            os.write(hdr);
            byte[] zeros = new byte[8192];
            int rem = dataBytes;
            while (rem > 0) {
                int w = Math.min(zeros.length, rem);
                os.write(zeros, 0, w);
                rem -= w;
            }
            os.flush();
        }
        return wav;
    }

    private static void writeAscii(byte[] dst, int off, String s) {
        for (int i = 0; i < s.length(); i++) {
            dst[off + i] = (byte) s.charAt(i);
        }
    }

    private static void writeLeInt(byte[] dst, int off, int val) {
        dst[off] = (byte) (val & 0xFF);
        dst[off + 1] = (byte) ((val >> 8) & 0xFF);
        dst[off + 2] = (byte) ((val >> 16) & 0xFF);
        dst[off + 3] = (byte) ((val >> 24) & 0xFF);
    }

    private static void writeLeShort(byte[] dst, int off, int val) {
        dst[off] = (byte) (val & 0xFF);
        dst[off + 1] = (byte) ((val >> 8) & 0xFF);
    }

    private static byte[] filePartHeader(String boundary, String fieldName, String fileName, String contentType) {
        String safeName = (fileName != null ? fileName : "file").replace("\"", "_");
        String s = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + fieldName + "\"; filename=\"" + safeName + "\"\r\n"
                + "Content-Type: " + contentType + "\r\n\r\n";
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static long streamFileTo(File file, OutputStream os, long uploadedSoFar,
                                     LongConsumer onBytesUploaded) throws IOException {
        byte[] buf = new byte[65536];
        long uploaded = uploadedSoFar;
        try (InputStream is = new BufferedInputStream(new FileInputStream(file), 65536)) {
            int n;
            while ((n = is.read(buf)) > 0) {
                os.write(buf, 0, n);
                uploaded += n;
                if (onBytesUploaded != null) {
                    onBytesUploaded.accept(uploaded);
                }
            }
        }
        return uploaded;
    }

    private static JSONObject requestJson(String method, String fullUrl, String token,
                                          int connectMs, int readMs) throws IOException {
        HttpURLConnection conn = openConnection(method, fullUrl, token, connectMs, readMs);
        try {
            return readJsonResponse(conn);
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection openConnection(String method, String fullUrl, String token,
                                                    int connectMs, int readMs) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(fullUrl).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(connectMs);
        conn.setReadTimeout(readMs);
        conn.setUseCaches(false);
        if (token != null && !token.trim().isEmpty()) {
            String t = token.trim();
            conn.setRequestProperty("Authorization", "Bearer " + t);
            conn.setRequestProperty("X-Auth-Token", t);
        }
        return conn;
    }

    private static JSONObject readJsonResponse(HttpURLConnection conn) throws IOException {
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            throw new HttpStatusException(code, readErrorMessage(conn, code));
        }
        String body = readStreamUtf8(conn.getInputStream());
        if (body.trim().isEmpty()) {
            return new JSONObject();
        }
        return new JSONObject(body);
    }

    private static String readErrorMessage(HttpURLConnection conn, int code) {
        try {
            InputStream err = conn.getErrorStream();
            if (err != null) {
                String body = readStreamUtf8(err);
                if (!body.trim().isEmpty()) {
                    try {
                        JSONObject obj = new JSONObject(body);
                        String e = obj.optString("error", "");
                        if (!e.isEmpty()) return "HTTP " + code + ": " + e;
                    } catch (Exception ignored) {}
                    return "HTTP " + code + ": " + body.trim();
                }
            }
        } catch (Exception ignored) {}
        return "HTTP " + code;
    }

    private static String readStreamUtf8(InputStream is) throws IOException {
        if (is == null) return "";
        try (InputStream in = is; ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                baos.write(buf, 0, n);
            }
            return baos.toString(StandardCharsets.UTF_8);
        }
    }

    private static String normalizeUrl(String raw) throws IOException {
        String norm = RenderEndpointStore.normalizeBaseUrl(raw);
        if (norm.isEmpty()) {
            throw new IOException("Server URL is empty");
        }
        return norm;
    }

    private static String encodeSeg(String s) {
        return URLEncoder.encode(s != null ? s : "", StandardCharsets.UTF_8).replace("+", "%20");
    }
}
