package com.daaw.avee.editor;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Persistent configuration store for local and remote HTTP render server endpoints.
 * Saved to {@code ~/.aveecraft/render_endpoints.json}.
 */
public class RenderEndpointStore {
    public enum TargetMode {
        LOCAL,
        SERVER
    }

    public static final class EndpointEntry {
        public String name;
        public String url;
        public String token;

        public EndpointEntry() {
            this("", "", "");
        }

        public EndpointEntry(String name, String url, String token) {
            this.name = name != null ? name : "";
            this.url = url != null ? url : "";
            this.token = token != null ? token : "";
        }

        public EndpointEntry copy() {
            return new EndpointEntry(name, url, token);
        }
    }

    private final File storageFile;
    public TargetMode targetMode = TargetMode.LOCAL;
    public int selectedEndpointIndex = 0;
    public boolean autoDownloadCompleted = true;
    public int localServerPort = 8080;
    public final List<EndpointEntry> endpoints = new ArrayList<>();

    public RenderEndpointStore() {
        this(defaultStorageFile());
    }

    public RenderEndpointStore(File storageFile) {
        this.storageFile = storageFile != null ? storageFile : defaultStorageFile();
        ensureDefaults();
    }

    public static File defaultStorageFile() {
        String home = System.getProperty("user.home", ".");
        return new File(new File(home, ".aveecraft"), "render_endpoints.json");
    }

    public static String normalizeBaseUrl(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return "";
        String lower = trimmed.toLowerCase(Locale.US);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            trimmed = "http://" + trimmed;
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    public void ensureDefaults() {
        if (endpoints.isEmpty()) {
            endpoints.add(new EndpointEntry("Local Server (127.0.0.1:8080)", "http://127.0.0.1:8080", ""));
        }
        if (selectedEndpointIndex < 0 || selectedEndpointIndex >= endpoints.size()) {
            selectedEndpointIndex = 0;
        }
    }

    public EndpointEntry getSelectedEndpoint() {
        ensureDefaults();
        return endpoints.get(selectedEndpointIndex);
    }

    public void upsertEndpoint(String name, String rawUrl, String token) {
        String url = normalizeBaseUrl(rawUrl);
        if (url.isEmpty()) return;
        String cleanName = (name == null || name.trim().isEmpty()) ? url : name.trim();
        String cleanToken = token != null ? token : "";
        for (int i = 0; i < endpoints.size(); i++) {
            EndpointEntry e = endpoints.get(i);
            if (normalizeBaseUrl(e.url).equalsIgnoreCase(url)) {
                e.name = cleanName;
                e.url = url;
                e.token = cleanToken;
                selectedEndpointIndex = i;
                return;
            }
        }
        endpoints.add(new EndpointEntry(cleanName, url, cleanToken));
        selectedEndpointIndex = endpoints.size() - 1;
    }

    public void removeSelectedEndpoint() {
        ensureDefaults();
        if (endpoints.size() <= 1) return;
        endpoints.remove(selectedEndpointIndex);
        if (selectedEndpointIndex >= endpoints.size()) {
            selectedEndpointIndex = endpoints.size() - 1;
        }
        ensureDefaults();
    }

    public void load() {
        if (!storageFile.isFile()) {
            ensureDefaults();
            return;
        }
        try {
            String raw = Files.readString(storageFile.toPath(), StandardCharsets.UTF_8);
            JSONObject obj = new JSONObject(raw);
            String modeStr = obj.optString("targetMode", "LOCAL");
            try {
                targetMode = TargetMode.valueOf(modeStr);
            } catch (IllegalArgumentException ignored) {
                targetMode = TargetMode.LOCAL;
            }
            selectedEndpointIndex = obj.optInt("selectedEndpointIndex", 0);
            autoDownloadCompleted = obj.optBoolean("autoDownloadCompleted", true);
            localServerPort = Math.max(1024, Math.min(65535, obj.optInt("localServerPort", 8080)));
            endpoints.clear();
            JSONArray arr = obj.optJSONArray("endpoints");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject item = arr.optJSONObject(i);
                    if (item == null) continue;
                    String url = normalizeBaseUrl(item.optString("url", ""));
                    if (url.isEmpty()) continue;
                    endpoints.add(new EndpointEntry(
                            item.optString("name", url),
                            url,
                            item.optString("token", "")));
                }
            }
        } catch (Exception ignored) {
        }
        ensureDefaults();
    }

    public void save() throws IOException {
        ensureDefaults();
        File parent = storageFile.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        JSONObject obj = new JSONObject();
        obj.put("targetMode", targetMode.name());
        obj.put("selectedEndpointIndex", selectedEndpointIndex);
        obj.put("autoDownloadCompleted", autoDownloadCompleted);
        obj.put("localServerPort", localServerPort);
        JSONArray arr = new JSONArray();
        for (EndpointEntry e : endpoints) {
            JSONObject item = new JSONObject();
            item.put("name", e.name);
            item.put("url", normalizeBaseUrl(e.url));
            item.put("token", e.token != null ? e.token : "");
            arr.put(item);
        }
        obj.put("endpoints", arr);
        Files.writeString(storageFile.toPath(), obj.toString(2), StandardCharsets.UTF_8);
    }
}
