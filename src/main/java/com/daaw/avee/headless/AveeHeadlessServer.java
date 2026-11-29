package com.daaw.avee.headless;

import com.daaw.avee.Common.UtilsFileSys;
import com.daaw.avee.editor.ExportConfig;
import com.daaw.avee.editor.ExportProcessLauncher;
import com.daaw.avee.editor.GpuBackend;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Desktop Headless HTTP Render Server + Sequential Export Worker Queue.
 * Compatible with the Android {@code HeadlessHttpServer} REST + multipart protocol.
 */
public class AveeHeadlessServer implements AutoCloseable {
    public static final String DEFAULT_HOST = "0.0.0.0";
    public static final int DEFAULT_PORT = 8080;

    private final String bindHost;
    private final int requestedPort;
    private final File jobsRootDir;
    private final GpuBackend.GpuPreference defaultGpu;
    private final String authToken;

    private final Map<String, RenderServerJob> jobsMap = new ConcurrentHashMap<>();
    private final List<String> jobOrder = Collections.synchronizedList(new ArrayList<>());
    private final LinkedBlockingQueue<RenderServerJob> renderQueue = new LinkedBlockingQueue<>();

    private volatile boolean running = false;
    private volatile boolean workerRunning = false;
    private volatile RenderServerJob activeJob = null;
    private volatile ExportProcessLauncher.RunningExport activeProcess = null;

    private ServerSocket serverSocket;
    private Thread acceptThread;
    private Thread workerThread;
    private ExecutorService clientPool;

    public AveeHeadlessServer(String bindHost, int requestedPort, File jobsRootDir,
                              GpuBackend.GpuPreference defaultGpu, String authToken) {
        this.bindHost = (bindHost == null || bindHost.trim().isEmpty()) ? DEFAULT_HOST : bindHost.trim();
        this.requestedPort = Math.max(0, Math.min(65535, requestedPort));
        this.jobsRootDir = jobsRootDir != null ? jobsRootDir : defaultJobsDir();
        this.defaultGpu = defaultGpu != null ? defaultGpu : GpuBackend.GpuPreference.AUTO;
        this.authToken = (authToken != null && !authToken.trim().isEmpty()) ? authToken.trim() : "";
    }

    public static File defaultJobsDir() {
        String home = System.getProperty("user.home", ".");
        return new File(new File(new File(home, ".aveecraft"), "render_server"), "jobs");
    }

    public synchronized void start() throws IOException {
        if (running) return;
        if (!jobsRootDir.exists() && !jobsRootDir.mkdirs()) {
            throw new IOException("Unable to create jobs directory: " + jobsRootDir.getAbsolutePath());
        }
        InetAddress addr = "0.0.0.0".equals(bindHost) || "::".equals(bindHost)
                ? null
                : InetAddress.getByName(bindHost);
        serverSocket = new ServerSocket(requestedPort, 50, addr);
        running = true;
        clientPool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "AveeHeadlessClient");
            t.setDaemon(true);
            return t;
        });

        startWorker();
        acceptThread = new Thread(() -> {
            while (running) {
                try {
                    final Socket sock = serverSocket.accept();
                    sock.setSoTimeout(300_000);
                    ExecutorService pool = clientPool;
                    if (pool != null && !pool.isShutdown()) {
                        pool.execute(() -> handleClient(sock));
                    } else {
                        sock.close();
                    }
                } catch (IOException e) {
                    if (running) {
                        e.printStackTrace();
                    }
                }
            }
        }, "AveeHeadlessAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    @Override
    public synchronized void close() {
        running = false;
        workerRunning = false;
        RenderServerJob cur = activeJob;
        if (cur != null) {
            cur.cancelled = true;
        }
        ExportProcessLauncher.RunningExport proc = activeProcess;
        if (proc != null) {
            proc.cancel();
        }
        if (workerThread != null) {
            workerThread.interrupt();
            workerThread = null;
        }
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {}
            serverSocket = null;
        }
        if (clientPool != null) {
            clientPool.shutdownNow();
            clientPool = null;
        }
    }

    public boolean isRunning() {
        return running && serverSocket != null && !serverSocket.isClosed();
    }

    public int getBoundPort() {
        ServerSocket ss = serverSocket;
        return ss != null ? ss.getLocalPort() : requestedPort;
    }

    public String getBindHost() {
        return bindHost;
    }

    public File getJobsRootDir() {
        return jobsRootDir;
    }

    public List<String> getLocalUrls() {
        int port = getBoundPort();
        List<String> urls = new ArrayList<>();
        if (!"0.0.0.0".equals(bindHost) && !"::".equals(bindHost)) {
            urls.add("http://" + bindHost + ":" + port + "/");
            return urls;
        }
        urls.add("http://127.0.0.1:" + port + "/");
        for (String ip : getLocalIpAddresses()) {
            String u = "http://" + ip + ":" + port + "/";
            if (!urls.contains(u)) {
                urls.add(u);
            }
        }
        return urls;
    }

    private void startWorker() {
        workerRunning = true;
        workerThread = new Thread(() -> {
            while (workerRunning) {
                RenderServerJob job = null;
                try {
                    job = renderQueue.take();
                    if (!workerRunning) break;
                    if (job.cancelled) {
                        markCancelled(job);
                        continue;
                    }
                    activeJob = job;
                    executeJob(job);
                } catch (InterruptedException ie) {
                    if (!workerRunning) break;
                } catch (Throwable t) {
                    if (job != null && !job.cancelled) {
                        job.status = "failed";
                        job.stage = "failed";
                        job.error = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                        job.statusText = "Export failed";
                        job.finishedAtMs = System.currentTimeMillis();
                    }
                } finally {
                    activeJob = null;
                    activeProcess = null;
                }
            }
        }, "AveeHeadlessServerWorker");
        workerThread.setDaemon(true);
        workerThread.start();
    }

    private void executeJob(RenderServerJob job) {
        job.startedAtMs = System.currentTimeMillis();
        job.status = "rendering";
        job.stage = "preparing";
        job.statusText = "Launching renderer...";
        job.progressPercent = 0;

        try {
            if (job.vizFile == null || !job.vizFile.isFile()) {
                throw new IllegalStateException("Template file missing");
            }
            if (job.jobDir != null && !job.jobDir.exists()) {
                job.jobDir.mkdirs();
            }

            ExportConfig cfg = new ExportConfig();
            cfg.gpuPreference = job.gpuPreference != null ? job.gpuPreference : defaultGpu;
            cfg.videoCodecIdx = job.videoCodecIndex == 2 ? 2 : (job.videoCodecIndex == 1 ? 1 : 0);
            cfg.videoCodecProfileIdx = Math.max(0, Math.min(2, job.videoCodecProfile));
            cfg.destinationDir = job.jobDir.getAbsolutePath();
            cfg.filename = UtilsFileSys.extractFilenameWithoutExt(job.outputName);
            cfg.width = Math.max(64, Math.min(7680, job.width));
            cfg.height = Math.max(64, Math.min(4320, job.height));
            cfg.forceCompatibleWH = job.forceCompatibleWh;
            cfg.fps = Math.max(1, Math.min(240, job.fps));
            cfg.videoBitrateMbps = Math.max(0.1f, Math.min(90.0f, job.videoBitrateMbps));
            cfg.highQualityBlur = job.highQualityBlur;
            cfg.hideAppLogo = job.hideAppLogo;
            cfg.transparentBackground = job.transparentBackground;
            cfg.exportAudio = job.exportAudio && (job.audioFile != null && job.audioFile.isFile());
            cfg.audioStereo = job.audioChannels != 1;
            cfg.audioBitrateKbps = Math.max(32.0f, Math.min(512.0f, job.audioBitrateKbps));
            cfg.startMs = Math.max(0L, job.startMs);
            cfg.endMs = job.endMs;
            cfg.previewOnly = job.previewOnly;
            cfg.vizPath = job.vizFile.getAbsolutePath();
            cfg.audioPath = (job.audioFile != null && job.audioFile.isFile()) ? job.audioFile.getAbsolutePath() : "";
            cfg.syntheticBeat = job.syntheticBeat || job.audioFile == null;
            cfg.outFilePath = job.outputFile.getAbsolutePath();

            final String[] workerErr = new String[]{""};
            ExportProcessLauncher.RunningExport proc = ExportProcessLauncher.startAsync(cfg, new ExportProcessLauncher.Listener() {
                @Override
                public void onGpuDetected(String gpu) {
                    job.activeGpu = gpu != null ? gpu : "";
                }

                @Override
                public void onEncoderSelected(String encoder) {
                    job.activeEncoder = encoder != null ? encoder : "";
                }

                @Override
                public void onProgress(int currentFrame, int totalFrames, float fps) {
                    job.stage = "encoding";
                    job.progressValue = currentFrame;
                    job.progressMax = Math.max(1, totalFrames);
                    job.progressPercent = Math.max(0, Math.min(100, Math.round((currentFrame * 100.0f) / job.progressMax)));
                    job.renderFps = fps;
                    job.statusText = String.format(Locale.US, "Rendering %d / %d frames (%.1f fps)",
                            currentFrame, job.progressMax, fps);
                }

                @Override
                public void onCompleted(String outputPath) {
                    job.statusText = "Finalizing output...";
                }

                @Override
                public void onError(String message) {
                    if (message != null && !message.isEmpty()) {
                        workerErr[0] = message;
                    }
                }
            });
            activeProcess = proc;
            int rc = proc.await();

            if (job.cancelled || proc.isCancelled()) {
                markCancelled(job);
                return;
            }
            if (rc == 0 && job.outputFile != null && job.outputFile.isFile() && job.outputFile.length() > 0) {
                job.status = "completed";
                job.stage = "completed";
                job.progressPercent = 100;
                job.progressValue = Math.max(1, job.progressMax);
                job.outputSizeBytes = job.outputFile.length();
                job.statusText = "Export completed";
                job.finishedAtMs = System.currentTimeMillis();
            } else {
                String msg = !workerErr[0].isEmpty() ? workerErr[0] : ("Export failed (exit=" + rc + ")");
                throw new RuntimeException(msg);
            }
        } catch (Throwable t) {
            if (job.cancelled) {
                markCancelled(job);
            } else {
                job.status = "failed";
                job.stage = "failed";
                job.error = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                job.statusText = "Export failed";
                job.finishedAtMs = System.currentTimeMillis();
            }
        } finally {
            if (job.deleteSourceVizOnFinish && job.vizFile != null && job.vizFile.isFile()) {
                job.vizFile.delete();
            }
            if (job.deleteSourceAudioOnFinish && job.audioFile != null && job.audioFile.isFile()) {
                job.audioFile.delete();
            }
        }
    }

    private static void markCancelled(RenderServerJob job) {
        job.status = "cancelled";
        job.stage = "cancelled";
        job.statusText = "Cancelled";
        job.finishedAtMs = System.currentTimeMillis();
        if (job.outputFile != null && job.outputFile.exists()) {
            job.outputFile.delete();
        }
    }

    public RenderServerJob submitJob(RenderServerJob job) {
        jobsMap.put(job.id, job);
        synchronized (jobOrder) {
            jobOrder.add(0, job.id);
        }
        renderQueue.offer(job);
        return job;
    }

    public List<RenderServerJob> listJobs() {
        List<RenderServerJob> out = new ArrayList<>();
        synchronized (jobOrder) {
            for (String id : jobOrder) {
                RenderServerJob j = jobsMap.get(id);
                if (j != null) out.add(j);
            }
        }
        return out;
    }

    public RenderServerJob getJob(String id) {
        return id != null ? jobsMap.get(id) : null;
    }

    public boolean cancelJob(String id) {
        RenderServerJob j = getJob(id);
        if (j == null) return false;
        j.cancelled = true;
        if ("queued".equals(j.status)) {
            markCancelled(j);
        }
        RenderServerJob cur = activeJob;
        if (cur == j && activeProcess != null) {
            activeProcess.cancel();
        }
        return true;
    }

    public boolean deleteJob(String id) {
        RenderServerJob j = getJob(id);
        if (j == null) return false;
        if ("rendering".equals(j.status) || "queued".equals(j.status)) {
            cancelJob(id);
        }
        jobsMap.remove(id);
        synchronized (jobOrder) {
            jobOrder.remove(id);
        }
        deleteDir(j.jobDir);
        return true;
    }

    private boolean isAuthorized(Map<String, String> headers, Map<String, String> queryParams) {
        if (authToken.isEmpty()) return true;
        String candidate = headers.get("x-auth-token");
        if (candidate == null || candidate.isEmpty()) {
            String auth = headers.get("authorization");
            if (auth != null && auth.toLowerCase(Locale.US).startsWith("bearer ")) {
                candidate = auth.substring("bearer ".length()).trim();
            }
        }
        if ((candidate == null || candidate.isEmpty()) && queryParams != null) {
            candidate = queryParams.get("token");
        }
        if (candidate == null) return false;
        return MessageDigest.isEqual(
                authToken.getBytes(StandardCharsets.UTF_8),
                candidate.getBytes(StandardCharsets.UTF_8));
    }

    private void handleClient(Socket sock) {
        try (Socket s = sock) {
            BufferedInputStream in = new BufferedInputStream(s.getInputStream(), 65536);
            OutputStream out = new BufferedOutputStream(s.getOutputStream(), 65536);

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;

            String[] reqParts = requestLine.split(" ");
            if (reqParts.length < 2) {
                sendJson(out, 400, errorJson("Malformed request line"));
                return;
            }
            String method = reqParts[0].toUpperCase(Locale.US);
            String rawTarget = reqParts[1];
            int qIdx = rawTarget.indexOf('?');
            String path = qIdx >= 0 ? rawTarget.substring(0, qIdx) : rawTarget;
            Map<String, String> queryParams = parseQueryParams(qIdx >= 0 ? rawTarget.substring(qIdx + 1) : "");

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.put(line.substring(0, colon).trim().toLowerCase(Locale.US),
                            line.substring(colon + 1).trim());
                }
            }

            if ("OPTIONS".equals(method)) {
                sendEmpty(out, 204);
                return;
            }

            if ("GET".equals(method) && ("/".equals(path) || "/index.html".equals(path))) {
                serveStaticHtml(out);
                return;
            }

            if (path.startsWith("/api/") && !isAuthorized(headers, queryParams)) {
                sendJson(out, 401, errorJson("Unauthorized: missing or invalid auth token"));
                return;
            }

            if ("GET".equals(method) && "/api/info".equals(path)) {
                sendJson(out, 200, buildInfoJson());
                return;
            }

            if ("GET".equals(method) && "/api/fs/list".equals(path)) {
                handleFsList(queryParams, out);
                return;
            }

            if ("GET".equals(method) && "/api/fs/download".equals(path)) {
                handleFsDownload(queryParams, headers, out);
                return;
            }

            if ("POST".equals(method) && "/api/fs/upload".equals(path)) {
                handleFsUpload(in, headers, queryParams, out);
                return;
            }

            if ("POST".equals(method) && "/api/fs/delete".equals(path)) {
                handleFsDelete(in, headers, out);
                return;
            }

            if ("POST".equals(method) && "/api/fs/rename".equals(path)) {
                handleFsRename(in, headers, out);
                return;
            }

            if ("POST".equals(method) && "/api/fs/move".equals(path)) {
                handleFsMove(in, headers, out);
                return;
            }

            if ("GET".equals(method) && "/api/jobs".equals(path)) {
                JSONObject res = new JSONObject();
                JSONArray arr = new JSONArray();
                for (RenderServerJob j : listJobs()) {
                    arr.put(j.toJson());
                }
                res.put("jobs", arr);
                sendJson(out, 200, res);
                return;
            }

            if ("POST".equals(method) && "/api/jobs".equals(path)) {
                handleCreateJob(in, headers, out);
                return;
            }

            if (path.startsWith("/api/jobs/")) {
                String rest = path.substring("/api/jobs/".length());
                if (rest.endsWith("/download") && "GET".equals(method)) {
                    String id = decodePathSegment(rest.substring(0, rest.length() - "/download".length()));
                    handleDownload(id, headers, out);
                    return;
                }
                if (rest.endsWith("/cancel") && "POST".equals(method)) {
                    String id = decodePathSegment(rest.substring(0, rest.length() - "/cancel".length()));
                    if (cancelJob(id)) {
                        RenderServerJob j = getJob(id);
                        sendJson(out, 200, j != null ? j.toJson() : new JSONObject());
                    } else {
                        sendJson(out, 404, errorJson("Job not found"));
                    }
                    return;
                }
                String id = decodePathSegment(rest);
                if ("GET".equals(method)) {
                    RenderServerJob j = getJob(id);
                    if (j == null) {
                        sendJson(out, 404, errorJson("Job not found"));
                    } else {
                        sendJson(out, 200, j.toJson());
                    }
                    return;
                }
                if ("DELETE".equals(method)) {
                    if (deleteJob(id)) {
                        JSONObject ok = new JSONObject();
                        ok.put("deleted", true);
                        sendJson(out, 200, ok);
                    } else {
                        sendJson(out, 404, errorJson("Job not found"));
                    }
                    return;
                }
            }

            sendJson(out, 404, errorJson("Not found: " + path));
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }

    private void serveStaticHtml(OutputStream out) throws IOException {
        byte[] body;
        try (InputStream is = AveeHeadlessServer.class.getResourceAsStream("/headless/render_server.html")) {
            if (is == null) {
                sendJson(out, 404, errorJson("Dashboard HTML resource not found"));
                return;
            }
            body = is.readAllBytes();
        }
        String hdr = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: text/html; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    private void handleCreateJob(InputStream rawIn, Map<String, String> headers, OutputStream out) throws Exception {
        String contentType = headers.get("content-type");
        if (contentType == null || !contentType.toLowerCase(Locale.US).contains("multipart/form-data")) {
            sendJson(out, 400, errorJson("Expected multipart/form-data"));
            return;
        }
        String boundary = extractBoundary(contentType);
        if (boundary == null || boundary.isEmpty()) {
            sendJson(out, 400, errorJson("Missing multipart boundary"));
            return;
        }

        InputStream bodyIn = wrapBodyStream(rawIn, headers);
        final String jobId = UUID.randomUUID().toString().substring(0, 8);
        final File jobDir = new File(jobsRootDir, jobId);
        if (!jobDir.exists()) {
            jobDir.mkdirs();
        }

        final RenderServerJob job = new RenderServerJob();
        job.id = jobId;
        job.jobDir = jobDir;

        final Map<String, ByteArrayOutputStream> textFields = new HashMap<>();
        final File[] uploadedViz = new File[1];
        final File[] uploadedAudio = new File[1];
        final String[] uploadedVizName = new String[]{""};
        final String[] uploadedAudioName = new String[]{""};

        try {
            MultipartStreamReader.parse(bodyIn, boundary, new MultipartStreamReader.PartHandler() {
                @Override
                public OutputStream openPart(String fieldName, String fileName, String partCt) throws IOException {
                    if ("viz".equals(fieldName) && fileName != null && !fileName.isEmpty()) {
                        String safe = UtilsFileSys.fixToValidFilename(new File(fileName).getName());
                        if (safe.isEmpty()) safe = "template.viz";
                        File f = new File(jobDir, "input_" + safe);
                        uploadedViz[0] = f;
                        uploadedVizName[0] = fileName;
                        return new BufferedOutputStream(new FileOutputStream(f), 65536);
                    }
                    if ("audio".equals(fieldName) && fileName != null && !fileName.isEmpty()) {
                        String safe = UtilsFileSys.fixToValidFilename(new File(fileName).getName());
                        if (safe.isEmpty()) safe = "audio.mp3";
                        File f = new File(jobDir, "audio_" + safe);
                        uploadedAudio[0] = f;
                        uploadedAudioName[0] = fileName;
                        return new BufferedOutputStream(new FileOutputStream(f), 65536);
                    }
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    if (fieldName != null) {
                        textFields.put(fieldName, baos);
                    }
                    return baos;
                }

                @Override
                public void closePart(String fieldName, String fileName, OutputStream partOut) throws IOException {
                    partOut.flush();
                    partOut.close();
                }
            });

            String vizPathField = getTextField(textFields, "vizPath");
            int presetIdx = parseIntField(textFields, "presetIndex", 0, 0, 17);
            job.presetIndex = presetIdx;

            if (uploadedViz[0] != null && uploadedViz[0].exists() && uploadedViz[0].length() > 0) {
                job.vizFile = uploadedViz[0];
                job.vizName = uploadedVizName[0];
                job.deleteSourceVizOnFinish = true;
            } else if (vizPathField != null && !vizPathField.trim().isEmpty()) {
                File f = new File(vizPathField.trim());
                if (!f.exists() || !f.isFile() || !f.canRead()) {
                    deleteDir(jobDir);
                    sendJson(out, 400, errorJson("Template file not found or unreadable: " + f.getAbsolutePath()));
                    return;
                }
                job.vizFile = f;
                job.vizName = f.getName();
                job.deleteSourceVizOnFinish = false;
            } else {
                String resPath = "/raw/visualizer_" + presetIdx + ".json";
                try (InputStream presetIs = AveeHeadlessServer.class.getResourceAsStream(resPath)) {
                    if (presetIs == null) {
                        deleteDir(jobDir);
                        sendJson(out, 400, errorJson("Preset template not found: " + resPath));
                        return;
                    }
                    File f = new File(jobDir, "preset_" + presetIdx + ".json");
                    Files.copy(presetIs, f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    job.vizFile = f;
                    job.vizName = "visualizer_" + presetIdx + ".json";
                    job.deleteSourceVizOnFinish = true;
                }
            }

            boolean syntheticBeat = parseBoolField(textFields, "syntheticBeat", false);
            String audioPathField = getTextField(textFields, "audioPath");
            if (uploadedAudio[0] != null && uploadedAudio[0].exists() && uploadedAudio[0].length() > 0) {
                job.audioFile = uploadedAudio[0];
                job.audioName = uploadedAudioName[0];
                job.deleteSourceAudioOnFinish = true;
                job.syntheticBeat = syntheticBeat;
            } else if (audioPathField != null && !audioPathField.trim().isEmpty()) {
                File f = new File(audioPathField.trim());
                if (!f.exists() || !f.isFile() || !f.canRead()) {
                    deleteDir(jobDir);
                    sendJson(out, 400, errorJson("Audio file not found or unreadable: " + f.getAbsolutePath()));
                    return;
                }
                job.audioFile = f;
                job.audioName = f.getName();
                job.deleteSourceAudioOnFinish = false;
                job.syntheticBeat = syntheticBeat;
            } else if (syntheticBeat) {
                job.audioFile = null;
                job.audioName = "synthetic_beat";
                job.deleteSourceAudioOnFinish = false;
                job.syntheticBeat = true;
            } else {
                deleteDir(jobDir);
                sendJson(out, 400, errorJson("Missing required 'audio' file upload, 'audioPath', or 'syntheticBeat=true'"));
                return;
            }

            job.width = parseIntField(textFields, "width", 1920, 64, 7680);
            job.height = parseIntField(textFields, "height", 1080, 64, 4320);
            job.fps = parseIntField(textFields, "fps", 60, 1, 240);
            job.videoBitrateMbps = parseFloatField(textFields, "videoBitrateMbps", 18.0f, 0.1f, 90.0f);
            job.videoCodecIndex = parseIntField(textFields, "videoCodecIndex", 0, -1, 100);
            job.videoCodecProfile = parseIntField(textFields, "videoCodecProfile", 0, 0, 5);
            job.audioBitrateKbps = parseFloatField(textFields, "audioBitrateKbps", 384.0f, 32.0f, 512.0f);
            job.audioChannels = parseIntField(textFields, "audioChannels", 2, 1, 2);
            job.exportAudio = parseBoolField(textFields, "exportAudio", true);
            job.forceCompatibleWh = parseBoolField(textFields, "forceCompatibleWh", true);
            job.highQualityBlur = parseBoolField(textFields, "highQualityBlur", true);
            job.hideAppLogo = parseBoolField(textFields, "hideAppLogo", false);
            job.transparentBackground = parseBoolField(textFields, "transparentBackground", false);
            if (job.transparentBackground && job.videoCodecIndex != 2) {
                job.videoCodecIndex = 2;
            }
            job.mutePlayback = parseBoolField(textFields, "mutePlayback", true);
            job.startMs = parseLongField(textFields, "startMs", 0L, 0L, Long.MAX_VALUE);
            job.endMs = parseLongField(textFields, "endMs", 0L, 0L, Long.MAX_VALUE);
            job.previewOnly = parseBoolField(textFields, "previewOnly", false);

            String gpuField = getTextField(textFields, "gpuPreference");
            if (gpuField != null && !gpuField.trim().isEmpty()) {
                try {
                    job.gpuPreference = GpuBackend.GpuPreference.valueOf(gpuField.trim().toUpperCase(Locale.US));
                } catch (IllegalArgumentException ignored) {
                    job.gpuPreference = defaultGpu;
                }
            } else {
                job.gpuPreference = defaultGpu;
            }

            String requestedName = getTextField(textFields, "filename");
            if (requestedName == null || requestedName.trim().isEmpty()) {
                requestedName = UtilsFileSys.extractFilenameWithoutExt(job.audioName) + " exported";
            }
            String safeBase = UtilsFileSys.fixToValidFilename(requestedName.trim());
            if (safeBase.isEmpty()) safeBase = "export_" + jobId;
            String lowerOut = safeBase.toLowerCase(Locale.US);
            if (lowerOut.endsWith(".mp4") || lowerOut.endsWith(".webm")) {
                safeBase = safeBase.substring(0, safeBase.lastIndexOf('.'));
            }
            String ext = (job.videoCodecIndex == 2 || job.transparentBackground) ? ".webm" : ".mp4";
            safeBase = safeBase + ext;
            job.outputName = safeBase;
            job.outputFile = new File(jobDir, safeBase);

            submitJob(job);
            sendJson(out, 202, job.toJson());
        } catch (Throwable t) {
            deleteDir(jobDir);
            sendJson(out, 400, errorJson("Upload parse error: " + t.getMessage()));
        }
    }

    private void handleDownload(String id, Map<String, String> headers, OutputStream out) throws IOException {
        RenderServerJob job = getJob(id);
        if (job == null || job.outputFile == null || !job.outputFile.exists()) {
            sendJson(out, 404, errorJson("Rendered file not found"));
            return;
        }
        streamFileWithRange(job.outputFile, job.outputName, guessContentType(job.outputName), headers, out);
    }

    private void handleFsList(Map<String, String> queryParams, OutputStream out) throws Exception {
        String requested = queryParams.get("path");
        File dir;
        if (requested == null || requested.trim().isEmpty()) {
            File home = new File(System.getProperty("user.home", "/"));
            dir = home.exists() ? home : new File("/");
        } else {
            dir = new File(requested.trim());
        }
        try {
            dir = dir.getCanonicalFile();
        } catch (IOException ignored) {
            dir = dir.getAbsoluteFile();
        }

        JSONObject res = new JSONObject();
        res.put("path", dir.getAbsolutePath());
        File parent = dir.getParentFile();
        res.put("parent", parent != null ? parent.getAbsolutePath() : JSONObject.NULL);
        res.put("exists", dir.exists());
        res.put("isDirectory", dir.isDirectory());
        res.put("canRead", dir.canRead());
        res.put("storagePermissionGranted", true);
        res.put("needsManageAllFilesAccess", false);

        JSONArray rootsArr = new JSONArray();
        for (Map.Entry<String, File> e : collectDesktopRoots().entrySet()) {
            JSONObject r = new JSONObject();
            r.put("label", e.getKey());
            r.put("path", e.getValue().getAbsolutePath());
            rootsArr.put(r);
        }
        res.put("roots", rootsArr);

        JSONArray entriesArr = new JSONArray();
        boolean listDenied = false;
        if (dir.exists() && dir.isDirectory()) {
            File[] children = dir.listFiles();
            if (children == null) {
                listDenied = true;
            } else {
                List<File> sorted = new ArrayList<>(children.length);
                for (File c : children) {
                    String name = c.getName();
                    if (!".".equals(name) && !"..".equals(name)) {
                        sorted.add(c);
                    }
                }
                sorted.sort(Comparator.comparing(File::isDirectory).reversed()
                        .thenComparing(File::getName, String.CASE_INSENSITIVE_ORDER));
                for (File c : sorted) {
                    JSONObject item = new JSONObject();
                    String name = c.getName();
                    boolean isDir = c.isDirectory();
                    item.put("name", name);
                    item.put("path", c.getAbsolutePath());
                    item.put("isDir", isDir);
                    item.put("canRead", c.canRead());
                    item.put("size", isDir ? 0L : c.length());
                    item.put("lastModified", c.lastModified());
                    String ext = "";
                    if (!isDir) {
                        int dot = name.lastIndexOf('.');
                        if (dot >= 0 && dot + 1 < name.length()) {
                            ext = name.substring(dot + 1).toLowerCase(Locale.US);
                        }
                    }
                    item.put("ext", ext);
                    entriesArr.put(item);
                }
            }
        }
        res.put("listDenied", listDenied);
        res.put("entries", entriesArr);
        sendJson(out, 200, res);
    }

    private void handleFsDownload(Map<String, String> queryParams, Map<String, String> headers, OutputStream out) throws IOException {
        String p = queryParams.get("path");
        if (p == null || p.trim().isEmpty()) {
            sendJson(out, 400, errorJson("Missing path parameter"));
            return;
        }
        File file = new File(p.trim());
        if (!file.exists() || !file.isFile() || !file.canRead()) {
            sendJson(out, 404, errorJson("File not found or unreadable"));
            return;
        }
        streamFileWithRange(file, file.getName(), guessContentType(file.getName()), headers, out);
    }

    private void handleFsUpload(InputStream rawIn, Map<String, String> headers,
                                Map<String, String> queryParams, OutputStream out) throws Exception {
        String contentType = headers.get("content-type");
        if (contentType == null || !contentType.toLowerCase(Locale.US).contains("multipart/form-data")) {
            sendJson(out, 400, errorJson("Expected multipart/form-data"));
            return;
        }
        String boundary = extractBoundary(contentType);
        if (boundary == null || boundary.isEmpty()) {
            sendJson(out, 400, errorJson("Missing multipart boundary"));
            return;
        }

        String dirParam = queryParams.get("dir");
        File targetDir = (dirParam == null || dirParam.trim().isEmpty())
                ? new File(System.getProperty("user.home", "/"))
                : new File(dirParam.trim());
        if (!targetDir.exists() || !targetDir.isDirectory()) {
            sendJson(out, 404, errorJson("Target directory does not exist: " + targetDir.getAbsolutePath()));
            return;
        }
        final boolean overwrite = "true".equalsIgnoreCase(queryParams.get("overwrite"))
                || "1".equals(queryParams.get("overwrite"));

        InputStream bodyIn = wrapBodyStream(rawIn, headers);
        final File[] tempFile = new File[1];
        final File[] finalFile = new File[1];
        final String[] uploadError = new String[1];
        final int[] uploadStatus = new int[]{400};

        try {
            MultipartStreamReader.parse(bodyIn, boundary, new MultipartStreamReader.PartHandler() {
                @Override
                public OutputStream openPart(String fieldName, String fileName, String partCt) throws IOException {
                    if ("file".equals(fieldName) && fileName != null && !fileName.isEmpty() && finalFile[0] == null) {
                        String safeName = sanitizeSingleFileName(fileName);
                        if (safeName == null) {
                            uploadStatus[0] = 400;
                            uploadError[0] = "Invalid file name";
                            throw new IOException(uploadError[0]);
                        }
                        File dest = new File(targetDir, safeName);
                        if (dest.exists()) {
                            if (dest.isDirectory()) {
                                uploadStatus[0] = 409;
                                uploadError[0] = "A folder with that name already exists";
                                throw new IOException(uploadError[0]);
                            }
                            if (!overwrite) {
                                uploadStatus[0] = 409;
                                uploadError[0] = "File already exists: " + safeName;
                                throw new IOException(uploadError[0]);
                            }
                        }
                        File tmp = new File(targetDir, ".upload_tmp_" + UUID.randomUUID().toString().substring(0, 8));
                        tempFile[0] = tmp;
                        finalFile[0] = dest;
                        return new BufferedOutputStream(new FileOutputStream(tmp), 65536);
                    }
                    return new ByteArrayOutputStream();
                }

                @Override
                public void closePart(String fieldName, String fileName, OutputStream partOut) throws IOException {
                    partOut.flush();
                    partOut.close();
                }
            });
        } catch (IOException e) {
            if (tempFile[0] != null && tempFile[0].exists()) {
                tempFile[0].delete();
            }
            sendJson(out, uploadStatus[0], errorJson(uploadError[0] != null ? uploadError[0] : ("Upload failed: " + e.getMessage())));
            return;
        }

        if (tempFile[0] == null || !tempFile[0].exists() || finalFile[0] == null) {
            sendJson(out, 400, errorJson("Missing required 'file' part"));
            return;
        }

        if (finalFile[0].exists() && overwrite && !finalFile[0].delete()) {
            tempFile[0].delete();
            sendJson(out, 403, errorJson("Cannot overwrite existing file"));
            return;
        }
        if (!tempFile[0].renameTo(finalFile[0])) {
            tempFile[0].delete();
            sendJson(out, 500, errorJson("Failed to finalize uploaded file"));
            return;
        }

        JSONObject ok = new JSONObject();
        ok.put("uploaded", true);
        ok.put("name", finalFile[0].getName());
        ok.put("path", finalFile[0].getAbsolutePath());
        ok.put("size", finalFile[0].length());
        sendJson(out, 200, ok);
    }

    private void handleFsDelete(InputStream rawIn, Map<String, String> headers, OutputStream out) throws Exception {
        JSONObject req = readJsonBody(rawIn, headers);
        String p = req != null ? req.optString("path", "").trim() : "";
        if (p.isEmpty()) {
            sendJson(out, 400, errorJson("Missing path"));
            return;
        }
        File target = new File(p);
        if (!target.exists()) {
            sendJson(out, 404, errorJson("Path does not exist"));
            return;
        }
        boolean deleted = target.isDirectory() ? deleteDirBool(target) : target.delete();
        if (!deleted) {
            sendJson(out, 403, errorJson("Cannot delete target"));
            return;
        }
        JSONObject ok = new JSONObject();
        ok.put("deleted", true);
        ok.put("path", target.getAbsolutePath());
        sendJson(out, 200, ok);
    }

    private void handleFsRename(InputStream rawIn, Map<String, String> headers, OutputStream out) throws Exception {
        JSONObject req = readJsonBody(rawIn, headers);
        String p = req != null ? req.optString("path", "").trim() : "";
        String newName = req != null ? req.optString("newName", "").trim() : "";
        if (p.isEmpty() || newName.isEmpty()) {
            sendJson(out, 400, errorJson("Missing path or newName"));
            return;
        }
        String safe = sanitizeSingleFileName(newName);
        if (safe == null) {
            sendJson(out, 400, errorJson("Invalid target name"));
            return;
        }
        File target = new File(p);
        if (!target.exists()) {
            sendJson(out, 404, errorJson("Source does not exist"));
            return;
        }
        File dest = new File(target.getParentFile(), safe);
        if (dest.exists()) {
            sendJson(out, 409, errorJson("Destination already exists"));
            return;
        }
        if (!target.renameTo(dest)) {
            sendJson(out, 403, errorJson("Rename failed"));
            return;
        }
        JSONObject ok = new JSONObject();
        ok.put("renamed", true);
        ok.put("path", dest.getAbsolutePath());
        sendJson(out, 200, ok);
    }

    private void handleFsMove(InputStream rawIn, Map<String, String> headers, OutputStream out) throws Exception {
        JSONObject req = readJsonBody(rawIn, headers);
        String p = req != null ? req.optString("path", "").trim() : "";
        String destPath = req != null ? req.optString("destPath", "").trim() : "";
        if (p.isEmpty() || destPath.isEmpty()) {
            sendJson(out, 400, errorJson("Missing path or destPath"));
            return;
        }
        File target = new File(p);
        if (!target.exists()) {
            sendJson(out, 404, errorJson("Source does not exist"));
            return;
        }
        File dest = new File(destPath);
        if (dest.exists() && dest.isDirectory()) {
            dest = new File(dest, target.getName());
        }
        if (dest.exists()) {
            sendJson(out, 409, errorJson("Destination already exists"));
            return;
        }
        if (dest.getParentFile() != null && !dest.getParentFile().exists()) {
            dest.getParentFile().mkdirs();
        }
        Files.move(target.toPath(), dest.toPath());
        JSONObject ok = new JSONObject();
        ok.put("moved", true);
        ok.put("oldPath", target.getAbsolutePath());
        ok.put("path", dest.getAbsolutePath());
        sendJson(out, 200, ok);
    }

    private Map<String, File> collectDesktopRoots() {
        Map<String, File> roots = new LinkedHashMap<>();
        File home = new File(System.getProperty("user.home", "/"));
        if (home.exists()) roots.put("Home", home);
        for (String sub : new String[]{"Music", "Videos", "Downloads"}) {
            File f = new File(home, sub);
            if (f.isDirectory()) roots.put(sub, f);
        }
        if (jobsRootDir.exists()) roots.put("Jobs", jobsRootDir);
        roots.put("/", new File("/"));
        return roots;
    }

    private JSONObject buildInfoJson() {
        JSONObject info = new JSONObject();
        try {
            GpuBackend.ProbeResult probe = GpuBackend.probe();
            GpuBackend.GpuPreference eff = GpuBackend.resolveEffectiveGpu(defaultGpu, probe);
            String gpuDesc = eff == GpuBackend.GpuPreference.EXTERNAL ? probe.externalName
                    : eff == GpuBackend.GpuPreference.INTEGRATED ? probe.integratedName
                    : "CPU Software";

            info.put("app", "AveeCraft Headless Render Server");
            info.put("platform", "desktop");
            info.put("version", readAppVersion());
            info.put("device", System.getProperty("os.name", "Desktop") + " / " + gpuDesc);
            info.put("port", getBoundPort());
            info.put("queueLength", renderQueue.size() + (activeJob != null ? 1 : 0));
            info.put("storagePermissionGranted", true);
            info.put("needsManageAllFilesAccess", false);
            info.put("defaultGpuPreference", defaultGpu.name());

            JSONArray ips = new JSONArray();
            for (String ip : getLocalIpAddresses()) {
                ips.put(ip);
            }
            info.put("ips", ips);

            JSONArray codecs = new JSONArray();
            codecs.put(new JSONObject().put("index", 0).put("name", ExportConfig.CODECS[0]).put("mime", "video/avc"));
            codecs.put(new JSONObject().put("index", 1).put("name", ExportConfig.CODECS[1]).put("mime", "video/hevc"));
            codecs.put(new JSONObject().put("index", 2).put("name", ExportConfig.CODECS[2]).put("mime", "video/x-vnd.on2.vp9"));
            info.put("codecs", codecs);
            info.put("defaultCodecIndex", 0);

            JSONArray profiles = new JSONArray();
            for (String p : ExportConfig.CODEC_PROFILES) {
                profiles.put(p);
            }
            info.put("profiles", profiles);

            JSONArray gpus = new JSONArray();
            for (GpuBackend.GpuPreference g : GpuBackend.GpuPreference.values()) {
                gpus.put(g.name());
            }
            info.put("gpuBackends", gpus);
        } catch (Exception ignored) {}
        return info;
    }

    private static String readAppVersion() {
        try (InputStream is = AveeHeadlessServer.class.getResourceAsStream("/aveecraft-version.properties")) {
            if (is != null) {
                Properties p = new Properties();
                p.load(is);
                String v = p.getProperty("numericVersion", "");
                if (!v.isEmpty()) return v;
            }
        } catch (Exception ignored) {}
        return "1.0.0";
    }

    public static List<String> getLocalIpAddresses() {
        List<String> list = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces();
            while (en != null && en.hasMoreElements()) {
                NetworkInterface ni = en.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (!addr.isLoopbackAddress() && addr instanceof Inet4Address) {
                        list.add(addr.getHostAddress());
                    }
                }
            }
        } catch (Exception ignored) {}
        Collections.sort(list);
        return list;
    }

    private static String sanitizeSingleFileName(String raw) {
        if (raw == null) return null;
        String base = raw.replace('\0', '_').trim();
        int slash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
        if (slash >= 0) {
            base = base.substring(slash + 1).trim();
        }
        if (base.isEmpty() || ".".equals(base) || "..".equals(base)) {
            return null;
        }
        return base;
    }

    private static JSONObject readJsonBody(InputStream rawIn, Map<String, String> headers) throws Exception {
        InputStream body = wrapBodyStream(rawIn, headers);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while (total < 65536 && (n = body.read(buf, 0, Math.min(buf.length, 65536 - total))) > 0) {
            baos.write(buf, 0, n);
            total += n;
        }
        String text = baos.toString(StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) return null;
        return new JSONObject(text);
    }

    private static String guessContentType(String name) {
        String lower = name != null ? name.toLowerCase(Locale.US) : "";
        if (lower.endsWith(".mp4") || lower.endsWith(".m4v")) return "video/mp4";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".mkv")) return "video/x-matroska";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".wav")) return "audio/wav";
        if (lower.endsWith(".flac")) return "audio/flac";
        if (lower.endsWith(".ogg") || lower.endsWith(".opus")) return "audio/ogg";
        if (lower.endsWith(".m4a") || lower.endsWith(".aac")) return "audio/mp4";
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".viz")) return "application/zip";
        return "application/octet-stream";
    }

    private void streamFileWithRange(File file, String downloadName, String contentType,
                                     Map<String, String> headers, OutputStream out) throws IOException {
        long fileLen = file.length();
        long start = 0;
        long end = fileLen - 1;
        boolean partial = false;

        String range = headers.get("range");
        if (range != null && range.startsWith("bytes=")) {
            String spec = range.substring("bytes=".length()).trim();
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                String sStart = spec.substring(0, dash).trim();
                String sEnd = spec.substring(dash + 1).trim();
                try {
                    if (!sStart.isEmpty()) {
                        start = Long.parseLong(sStart);
                        end = sEnd.isEmpty() ? (fileLen - 1) : Math.min(fileLen - 1, Long.parseLong(sEnd));
                    } else if (!sEnd.isEmpty()) {
                        long suffix = Long.parseLong(sEnd);
                        start = Math.max(0, fileLen - suffix);
                        end = fileLen - 1;
                    }
                    partial = true;
                } catch (NumberFormatException ignored) {}
            }
        }

        if (fileLen == 0) {
            String hdr = "HTTP/1.1 200 OK\r\nContent-Type: " + contentType + "\r\nContent-Length: 0\r\n"
                    + "Access-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n";
            out.write(hdr.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            return;
        }

        if (start < 0 || start > end || start >= fileLen) {
            String hdr = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + fileLen + "\r\nConnection: close\r\n\r\n";
            out.write(hdr.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            return;
        }

        long contentLen = (end - start) + 1;
        String safeFile = (downloadName != null ? downloadName : file.getName()).replace("\"", "_");
        StringBuilder sb = new StringBuilder();
        sb.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        sb.append("Content-Type: ").append(contentType).append("\r\n");
        sb.append("Accept-Ranges: bytes\r\n");
        sb.append("Content-Length: ").append(contentLen).append("\r\n");
        sb.append("Content-Disposition: attachment; filename=\"").append(safeFile).append("\"\r\n");
        sb.append("Access-Control-Allow-Origin: *\r\n");
        if (partial) {
            sb.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(fileLen).append("\r\n");
        }
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));

        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            raf.seek(start);
            byte[] buf = new byte[65536];
            long remaining = contentLen;
            while (remaining > 0) {
                int toRead = (int) Math.min(buf.length, remaining);
                int n = raf.read(buf, 0, toRead);
                if (n < 0) break;
                out.write(buf, 0, n);
                remaining -= n;
            }
        }
        out.flush();
    }

    private static InputStream wrapBodyStream(InputStream rawIn, Map<String, String> headers) {
        String te = headers.get("transfer-encoding");
        if (te != null && te.toLowerCase(Locale.US).contains("chunked")) {
            return new ChunkedInputStream(rawIn);
        }
        String cl = headers.get("content-length");
        if (cl != null) {
            long len = Long.parseLong(cl.trim());
            return new BoundedInputStream(rawIn, len);
        }
        return rawIn;
    }

    private static String extractBoundary(String contentType) {
        for (String part : contentType.split(";")) {
            String t = part.trim();
            if (t.toLowerCase(Locale.US).startsWith("boundary=")) {
                String b = t.substring("boundary=".length()).trim();
                if (b.length() >= 2 && b.startsWith("\"") && b.endsWith("\"")) {
                    b = b.substring(1, b.length() - 1);
                }
                return b;
            }
        }
        return null;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        boolean any = false;
        while ((b = in.read()) != -1) {
            any = true;
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
        }
        if (!any && baos.size() == 0) return null;
        return baos.toString(StandardCharsets.ISO_8859_1);
    }

    private static void sendJson(OutputStream out, int code, JSONObject obj) throws IOException {
        byte[] bytes = obj.toString().getBytes(StandardCharsets.UTF_8);
        String hdr = "HTTP/1.1 " + code + " " + statusText(code) + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS\r\n"
                + "Access-Control-Allow-Headers: Content-Type, Range, Authorization, X-Auth-Token\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.ISO_8859_1));
        out.write(bytes);
        out.flush();
    }

    private static void sendEmpty(OutputStream out, int code) throws IOException {
        String hdr = "HTTP/1.1 " + code + " " + statusText(code) + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS\r\n"
                + "Access-Control-Allow-Headers: Content-Type, Range, Authorization, X-Auth-Token\r\n"
                + "Content-Length: 0\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private static String statusText(int code) {
        switch (code) {
            case 200: return "OK";
            case 202: return "Accepted";
            case 204: return "No Content";
            case 206: return "Partial Content";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 409: return "Conflict";
            case 416: return "Range Not Satisfiable";
            case 500: return "Internal Server Error";
            default: return "Error";
        }
    }

    private static JSONObject errorJson(String msg) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("error", msg != null ? msg : "Unknown error");
        } catch (Exception ignored) {}
        return obj;
    }

    private static String getTextField(Map<String, ByteArrayOutputStream> map, String key) {
        ByteArrayOutputStream baos = map.get(key);
        if (baos == null) return null;
        return baos.toString(StandardCharsets.UTF_8);
    }

    private static int parseIntField(Map<String, ByteArrayOutputStream> map, String key, int def, int min, int max) {
        String v = getTextField(map, key);
        if (v == null || v.trim().isEmpty()) return def;
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(v.trim())));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static long parseLongField(Map<String, ByteArrayOutputStream> map, String key, long def, long min, long max) {
        String v = getTextField(map, key);
        if (v == null || v.trim().isEmpty()) return def;
        try {
            return Math.max(min, Math.min(max, Long.parseLong(v.trim())));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static float parseFloatField(Map<String, ByteArrayOutputStream> map, String key, float def, float min, float max) {
        String v = getTextField(map, key);
        if (v == null || v.trim().isEmpty()) return def;
        try {
            return Math.max(min, Math.min(max, Float.parseFloat(v.trim())));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static boolean parseBoolField(Map<String, ByteArrayOutputStream> map, String key, boolean def) {
        String v = getTextField(map, key);
        if (v == null || v.trim().isEmpty()) return def;
        String t = v.trim().toLowerCase(Locale.US);
        return "true".equals(t) || "1".equals(t) || "yes".equals(t) || "on".equals(t);
    }

    private static Map<String, String> parseQueryParams(String query) {
        Map<String, String> map = new HashMap<>();
        if (query == null || query.isEmpty()) return map;
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? decodePathSegment(pair.substring(0, eq)) : decodePathSegment(pair);
            String v = eq >= 0 ? decodePathSegment(pair.substring(eq + 1)) : "";
            map.put(k, v);
        }
        return map;
    }

    private static String decodePathSegment(String s) {
        try {
            return URLDecoder.decode(s, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return s;
        }
    }

    private static void deleteDir(File dir) {
        deleteDirBool(dir);
    }

    private static boolean deleteDirBool(File dir) {
        if (dir == null || !dir.exists()) return false;
        File[] children = dir.listFiles();
        if (children != null) {
            for (File c : children) {
                deleteDirBool(c);
            }
        }
        return dir.delete();
    }

    private static class BoundedInputStream extends InputStream {
        private final InputStream in;
        private long remaining;

        BoundedInputStream(InputStream in, long remaining) {
            this.in = in;
            this.remaining = remaining;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) return -1;
            int b = in.read();
            if (b >= 0) remaining--;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int toRead = (int) Math.min(len, remaining);
            int n = in.read(b, off, toRead);
            if (n > 0) remaining -= n;
            return n;
        }
    }

    private static class ChunkedInputStream extends InputStream {
        private final InputStream in;
        private long chunkRemaining = 0;
        private boolean eof = false;

        ChunkedInputStream(InputStream in) {
            this.in = in;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : (one[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (eof) return -1;
            if (chunkRemaining == 0) {
                String line = readLine(in);
                if (line == null) throw new EOFException("Unexpected EOF in chunked header");
                int semi = line.indexOf(';');
                if (semi >= 0) line = line.substring(0, semi);
                chunkRemaining = Long.parseLong(line.trim(), 16);
                if (chunkRemaining == 0) {
                    readLine(in);
                    eof = true;
                    return -1;
                }
            }
            int toRead = (int) Math.min(len, chunkRemaining);
            int n = in.read(b, off, toRead);
            if (n < 0) throw new EOFException("Unexpected EOF in chunked body");
            chunkRemaining -= n;
            if (chunkRemaining == 0) {
                readLine(in);
            }
            return n;
        }
    }
}
