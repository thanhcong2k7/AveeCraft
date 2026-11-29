package com.daaw.avee.editor;

import com.daaw.avee.comp.Visualizer.CustomScene;
import com.daaw.avee.comp.Visualizer.Graphic.RendererCore;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Thread-safe render queue supporting both local {@link ExportWorker} execution
 * and remote HTTP server endpoint execution ({@link RemoteRenderClient}).
 */
public class RenderQueueManager {

    public enum ItemState {
        QUEUED,
        UPLOADING,
        REMOTE_QUEUED,
        RENDERING,
        DOWNLOADING,
        COMPLETED,
        FAILED,
        CANCELLED
    }

    public static final class QueueItem {
        public final String id;
        public final ExportConfig config;
        public final RenderEndpointStore.TargetMode targetMode;
        public final String serverUrl;
        public final String serverToken;
        public final boolean autoDownload;
        public final File stagedVizFile;
        public final File localOutputFile;
        public final long createdAtMs = System.currentTimeMillis();

        public volatile long startedAtMs = 0L;
        public volatile long finishedAtMs = 0L;
        public volatile ItemState state = ItemState.QUEUED;
        public volatile String statusText = "Queued";
        public volatile String error = "";
        public volatile String activeGpu = "";
        public volatile String activeEncoder = "";
        public volatile int progressCur = 0;
        public volatile int progressTotal = 1;
        public volatile float progressFraction = 0f;
        public volatile float renderFps = 0f;
        public volatile long uploadedBytes = 0L;
        public volatile long uploadTotalBytes = 0L;
        public volatile long downloadedBytes = 0L;
        public volatile long downloadTotalBytes = 0L;
        public volatile String remoteJobId = "";
        public volatile boolean remoteDownloaded = false;
        public volatile boolean cancelRequested = false;

        volatile ExportProcessLauncher.RunningExport localProcess = null;

        QueueItem(String id, ExportConfig config, RenderEndpointStore.TargetMode targetMode,
                  String serverUrl, String serverToken, boolean autoDownload,
                  File stagedVizFile, File localOutputFile) {
            this.id = id;
            this.config = config;
            this.targetMode = targetMode;
            this.serverUrl = serverUrl != null ? serverUrl : "";
            this.serverToken = serverToken != null ? serverToken : "";
            this.autoDownload = autoDownload;
            this.stagedVizFile = stagedVizFile;
            this.localOutputFile = localOutputFile;
        }

        public boolean isTerminal() {
            return state == ItemState.COMPLETED || state == ItemState.FAILED || state == ItemState.CANCELLED;
        }

        public boolean isActiveWork() {
            return state == ItemState.QUEUED
                    || state == ItemState.UPLOADING
                    || state == ItemState.REMOTE_QUEUED
                    || state == ItemState.RENDERING
                    || state == ItemState.DOWNLOADING;
        }
    }

    private final File stagingDir;
    private final Object lock = new Object();
    private final List<QueueItem> items = new ArrayList<>();
    private final Thread localWorkerThread;
    private final Thread remoteDispatchThread;
    private final Thread remotePollThread;

    private volatile boolean shutdownRequested = false;
    private volatile boolean paused = false;

    public RenderQueueManager() {
        this(defaultStagingDir());
    }

    public RenderQueueManager(File stagingDir) {
        this.stagingDir = stagingDir != null ? stagingDir : defaultStagingDir();
        if (!this.stagingDir.exists()) {
            this.stagingDir.mkdirs();
        }

        this.localWorkerThread = new Thread(this::localWorkerLoop, "AveeLocalQueueWorker");
        this.localWorkerThread.setDaemon(true);
        this.localWorkerThread.start();

        this.remoteDispatchThread = new Thread(this::remoteDispatchLoop, "AveeRemoteQueueDispatch");
        this.remoteDispatchThread.setDaemon(true);
        this.remoteDispatchThread.start();

        this.remotePollThread = new Thread(this::remotePollLoop, "AveeRemoteQueuePoll");
        this.remotePollThread.setDaemon(true);
        this.remotePollThread.start();
    }

    public static File defaultStagingDir() {
        String home = System.getProperty("user.home", ".");
        return new File(new File(home, ".aveecraft"), "queue_staging");
    }

    public QueueItem enqueue(CustomScene scene, RendererCore rendererCore, ExportConfig baseCfg,
                             RenderEndpointStore.TargetMode targetMode,
                             String serverUrl, String serverToken, boolean autoDownload) throws IOException {
        if (scene == null) {
            throw new IOException("No visualizer scene loaded");
        }
        if (!stagingDir.exists()) {
            stagingDir.mkdirs();
        }
        String id = UUID.randomUUID().toString().substring(0, 8);
        File stagedViz = new File(stagingDir, "queue_scene_" + id + ".viz");
        VizArchiveManager.saveViz(stagedViz, scene, rendererCore);

        ExportConfig cfg = baseCfg.copy();
        cfg.vizPath = stagedViz.getAbsolutePath();
        File desiredOut = cfg.resolvedOutputFile();
        File uniqueOut = reserveUniqueOutputFile(desiredOut);
        if (uniqueOut.getParentFile() != null && !uniqueOut.getParentFile().exists()) {
            uniqueOut.getParentFile().mkdirs();
        }
        cfg.outFilePath = uniqueOut.getAbsolutePath();

        String normUrl = targetMode == RenderEndpointStore.TargetMode.SERVER
                ? RenderEndpointStore.normalizeBaseUrl(serverUrl)
                : "";
        QueueItem item = new QueueItem(id, cfg, targetMode, normUrl, serverToken, autoDownload, stagedViz, uniqueOut);
        item.progressTotal = estimateTotalFrames(cfg);

        synchronized (lock) {
            items.add(item);
            lock.notifyAll();
        }
        return item;
    }

    private File reserveUniqueOutputFile(File desiredOut) {
        synchronized (lock) {
            String basePath = desiredOut.getAbsolutePath();
            String stem = basePath;
            String ext = "";
            int dot = basePath.lastIndexOf('.');
            if (dot > basePath.lastIndexOf(File.separatorChar)) {
                stem = basePath.substring(0, dot);
                ext = basePath.substring(dot);
            }
            File candidate = desiredOut;
            int idx = 2;
            while (isOutputReservedByActiveItem(candidate)) {
                candidate = new File(stem + "_" + (idx++) + ext);
            }
            return candidate;
        }
    }

    private boolean isOutputReservedByActiveItem(File candidate) {
        String p = candidate.getAbsolutePath();
        for (QueueItem item : items) {
            if (item.localOutputFile != null
                    && item.localOutputFile.getAbsolutePath().equalsIgnoreCase(p)
                    && !item.isTerminal()) {
                return true;
            }
        }
        return false;
    }

    private static int estimateTotalFrames(ExportConfig cfg) {
        long durMs = cfg.previewOnly
                ? Math.min(5000L, Math.max(1000L, cfg.endMs - cfg.startMs))
                : Math.max(1000L, cfg.endMs - cfg.startMs);
        return Math.max(1, (int) Math.round((durMs / 1000.0) * Math.max(1, cfg.fps)));
    }

    public List<QueueItem> getItemsSnapshot() {
        synchronized (lock) {
            return new ArrayList<>(items);
        }
    }

    public QueueItem getItem(String id) {
        synchronized (lock) {
            for (QueueItem item : items) {
                if (item.id.equals(id)) return item;
            }
            return null;
        }
    }

    public boolean hasActiveLocalJob() {
        synchronized (lock) {
            for (QueueItem item : items) {
                if (item.targetMode == RenderEndpointStore.TargetMode.LOCAL
                        && item.state == ItemState.RENDERING) {
                    return true;
                }
            }
            return false;
        }
    }

    public boolean hasActiveJobs() {
        synchronized (lock) {
            for (QueueItem item : items) {
                if (item.isActiveWork()) return true;
            }
            return false;
        }
    }

    public int getActiveCount() {
        synchronized (lock) {
            int count = 0;
            for (QueueItem item : items) {
                if (item.isActiveWork()) count++;
            }
            return count;
        }
    }

    public float getOverallProgressFraction() {
        synchronized (lock) {
            int active = 0;
            float sum = 0f;
            for (QueueItem item : items) {
                if (item.isActiveWork()) {
                    active++;
                    sum += Math.max(0f, Math.min(1f, item.progressFraction));
                }
            }
            return active > 0 ? (sum / active) : 0f;
        }
    }

    public boolean isPaused() {
        return paused;
    }

    public void setPaused(boolean paused) {
        synchronized (lock) {
            this.paused = paused;
            lock.notifyAll();
        }
    }

    public void cancelItem(String id) {
        QueueItem target = null;
        synchronized (lock) {
            for (QueueItem item : items) {
                if (item.id.equals(id)) {
                    target = item;
                    break;
                }
            }
            if (target == null || target.isTerminal()) return;
            target.cancelRequested = true;
            target.statusText = "Cancelling...";
            if (target.state == ItemState.QUEUED) {
                target.state = ItemState.CANCELLED;
                target.statusText = "Cancelled";
                target.finishedAtMs = System.currentTimeMillis();
                lock.notifyAll();
                return;
            }
        }

        ExportProcessLauncher.RunningExport lp = target.localProcess;
        if (lp != null) {
            lp.cancel();
        }
        String rId = target.remoteJobId;
        if (target.targetMode == RenderEndpointStore.TargetMode.SERVER && rId != null && !rId.isEmpty()) {
            final QueueItem cancelTarget = target;
            Thread t = new Thread(() -> {
                try {
                    RemoteRenderClient.cancelJob(cancelTarget.serverUrl, cancelTarget.serverToken, rId);
                } catch (Exception ignored) {}
                cancelTarget.state = ItemState.CANCELLED;
                cancelTarget.statusText = "Cancelled";
                cancelTarget.finishedAtMs = System.currentTimeMillis();
            }, "AveeRemoteCancel");
            t.setDaemon(true);
            t.start();
        }
    }

    public void cancelAll() {
        List<String> ids = new ArrayList<>();
        synchronized (lock) {
            for (QueueItem item : items) {
                if (!item.isTerminal()) ids.add(item.id);
            }
        }
        for (String id : ids) {
            cancelItem(id);
        }
    }

    public void retryItem(String id) {
        synchronized (lock) {
            for (QueueItem item : items) {
                if (!item.id.equals(id)) continue;
                if (item.state != ItemState.FAILED && item.state != ItemState.CANCELLED) return;
                if (item.stagedVizFile == null || !item.stagedVizFile.isFile()) {
                    item.error = "Staged scene archive missing; please enqueue again.";
                    return;
                }
                item.cancelRequested = false;
                item.error = "";
                item.remoteJobId = "";
                item.remoteDownloaded = false;
                item.progressCur = 0;
                item.progressFraction = 0f;
                item.renderFps = 0f;
                item.uploadedBytes = 0L;
                item.downloadedBytes = 0L;
                item.startedAtMs = 0L;
                item.finishedAtMs = 0L;
                item.statusText = "Queued (retry)";
                item.state = ItemState.QUEUED;
                lock.notifyAll();
                return;
            }
        }
    }

    public void removeItem(String id) {
        QueueItem removed = null;
        synchronized (lock) {
            for (int i = 0; i < items.size(); i++) {
                if (items.get(i).id.equals(id)) {
                    QueueItem candidate = items.get(i);
                    if (!candidate.isTerminal()) {
                        return;
                    }
                    removed = items.remove(i);
                    break;
                }
            }
        }
        if (removed != null && removed.stagedVizFile != null && removed.stagedVizFile.exists()) {
            removed.stagedVizFile.delete();
        }
    }

    public void clearFinished() {
        List<File> toDelete = new ArrayList<>();
        synchronized (lock) {
            for (int i = items.size() - 1; i >= 0; i--) {
                QueueItem item = items.get(i);
                if (item.isTerminal()) {
                    if (item.stagedVizFile != null) toDelete.add(item.stagedVizFile);
                    items.remove(i);
                }
            }
        }
        for (File f : toDelete) {
            if (f.exists()) f.delete();
        }
    }

    public void downloadRemoteItem(String id) {
        QueueItem item = getItem(id);
        if (item == null || item.targetMode != RenderEndpointStore.TargetMode.SERVER) return;
        if (item.remoteJobId == null || item.remoteJobId.isEmpty()) return;
        if (item.state == ItemState.DOWNLOADING) return;

        item.state = ItemState.DOWNLOADING;
        item.statusText = "Downloading video...";
        item.error = "";
        Thread t = new Thread(() -> performDownload(item), "AveeRemoteManualDownload");
        t.setDaemon(true);
        t.start();
    }

    public void shutdown() {
        shutdownRequested = true;
        cancelAll();
        synchronized (lock) {
            lock.notifyAll();
        }
        localWorkerThread.interrupt();
        remoteDispatchThread.interrupt();
        remotePollThread.interrupt();
        synchronized (lock) {
            for (QueueItem item : items) {
                if (item.stagedVizFile != null && item.stagedVizFile.exists()) {
                    item.stagedVizFile.delete();
                }
            }
        }
    }

    private QueueItem pollNextQueued(RenderEndpointStore.TargetMode mode) throws InterruptedException {
        synchronized (lock) {
            while (!shutdownRequested) {
                if (!paused) {
                    for (QueueItem item : items) {
                        if (item.targetMode == mode && item.state == ItemState.QUEUED && !item.cancelRequested) {
                            return item;
                        }
                    }
                }
                lock.wait(500L);
            }
            return null;
        }
    }

    private void localWorkerLoop() {
        while (!shutdownRequested) {
            try {
                QueueItem item = pollNextQueued(RenderEndpointStore.TargetMode.LOCAL);
                if (item == null) break;
                runLocalItem(item);
            } catch (InterruptedException ie) {
                if (shutdownRequested) break;
            } catch (Throwable t) {
                t.printStackTrace();
            }
        }
    }

    private void runLocalItem(QueueItem item) {
        item.startedAtMs = System.currentTimeMillis();
        item.state = ItemState.RENDERING;
        item.statusText = "Initializing OpenGL + FFmpeg...";
        item.progressCur = 0;
        item.progressFraction = 0f;
        item.error = "";

        final String[] errHolder = new String[]{""};
        try {
            ExportProcessLauncher.RunningExport proc = ExportProcessLauncher.startAsync(item.config, new ExportProcessLauncher.Listener() {
                @Override
                public void onGpuDetected(String gpu) {
                    item.activeGpu = gpu != null ? gpu : "";
                }

                @Override
                public void onEncoderSelected(String encoder) {
                    item.activeEncoder = encoder != null ? encoder : "";
                }

                @Override
                public void onProgress(int currentFrame, int totalFrames, float fps) {
                    item.progressCur = currentFrame;
                    item.progressTotal = Math.max(1, totalFrames);
                    item.progressFraction = Math.max(0f, Math.min(1f, (float) currentFrame / item.progressTotal));
                    item.renderFps = fps;
                    item.statusText = String.format(Locale.US, "Rendering %d / %d frames (%.1f fps)",
                            currentFrame, item.progressTotal, fps);
                }

                @Override
                public void onCompleted(String outputPath) {
                    item.statusText = "Finalizing video...";
                }

                @Override
                public void onError(String message) {
                    if (message != null && !message.isEmpty()) {
                        errHolder[0] = message;
                    }
                }
            });
            item.localProcess = proc;
            int rc = proc.await();
            item.localProcess = null;

            if (item.cancelRequested || proc.isCancelled()) {
                item.state = ItemState.CANCELLED;
                item.statusText = "Cancelled";
                item.finishedAtMs = System.currentTimeMillis();
                if (item.localOutputFile != null && item.localOutputFile.exists()) {
                    item.localOutputFile.delete();
                }
                return;
            }
            if (rc == 0 && item.localOutputFile != null && item.localOutputFile.isFile() && item.localOutputFile.length() > 0) {
                item.progressCur = item.progressTotal;
                item.progressFraction = 1f;
                item.state = ItemState.COMPLETED;
                item.statusText = "Completed (" + item.localOutputFile.getName() + ")";
                item.finishedAtMs = System.currentTimeMillis();
            } else {
                item.state = ItemState.FAILED;
                item.error = !errHolder[0].isEmpty() ? errHolder[0] : ("Export exited with code " + rc);
                item.statusText = "Failed";
                item.finishedAtMs = System.currentTimeMillis();
            }
        } catch (Throwable t) {
            item.localProcess = null;
            if (item.cancelRequested) {
                item.state = ItemState.CANCELLED;
                item.statusText = "Cancelled";
            } else {
                item.state = ItemState.FAILED;
                item.error = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                item.statusText = "Failed";
            }
            item.finishedAtMs = System.currentTimeMillis();
        }
    }

    private void remoteDispatchLoop() {
        while (!shutdownRequested) {
            try {
                QueueItem item = pollNextQueued(RenderEndpointStore.TargetMode.SERVER);
                if (item == null) break;
                dispatchRemoteItem(item);
            } catch (InterruptedException ie) {
                if (shutdownRequested) break;
            } catch (Throwable t) {
                t.printStackTrace();
            }
        }
    }

    private void dispatchRemoteItem(QueueItem item) {
        item.startedAtMs = System.currentTimeMillis();
        item.state = ItemState.UPLOADING;
        item.statusText = "Connecting to server...";
        item.error = "";

        try {
            RemoteRenderClient.ServerInfo info = null;
            try {
                info = RemoteRenderClient.fetchServerInfo(item.serverUrl, item.serverToken);
                if (info != null && info.device != null && !info.device.isEmpty()) {
                    item.activeGpu = info.device;
                }
            } catch (RemoteRenderClient.HttpStatusException authErr) {
                throw authErr;
            } catch (IOException ignored) {
            }

            if (item.cancelRequested) {
                item.state = ItemState.CANCELLED;
                item.statusText = "Cancelled";
                item.finishedAtMs = System.currentTimeMillis();
                return;
            }

            File audioFile = (item.config.audioPath != null && !item.config.audioPath.isEmpty())
                    ? new File(item.config.audioPath)
                    : null;
            item.uploadTotalBytes = item.stagedVizFile.length() + (audioFile != null && audioFile.isFile() ? audioFile.length() : 0L);
            item.statusText = "Uploading template & audio...";

            RemoteRenderClient.RemoteJobSnapshot snap = RemoteRenderClient.submitJob(
                    item.serverUrl,
                    item.serverToken,
                    item.stagedVizFile,
                    audioFile,
                    item.config,
                    info,
                    bytes -> {
                        item.uploadedBytes = bytes;
                        if (item.uploadTotalBytes > 0) {
                            float f = Math.min(1f, (float) bytes / Math.max(1L, item.uploadTotalBytes));
                            item.statusText = String.format(Locale.US, "Uploading... %.0f%%", f * 100f);
                        }
                    });

            item.remoteJobId = snap.id;
            applyRemoteSnapshot(item, snap);
            synchronized (lock) {
                lock.notifyAll();
            }
        } catch (Throwable t) {
            if (item.cancelRequested) {
                item.state = ItemState.CANCELLED;
                item.statusText = "Cancelled";
            } else {
                item.state = ItemState.FAILED;
                item.error = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                item.statusText = "Upload failed";
            }
            item.finishedAtMs = System.currentTimeMillis();
        }
    }

    private void remotePollLoop() {
        while (!shutdownRequested) {
            try {
                List<QueueItem> activeRemote = new ArrayList<>();
                synchronized (lock) {
                    for (QueueItem item : items) {
                        if (item.targetMode == RenderEndpointStore.TargetMode.SERVER
                                && (item.state == ItemState.REMOTE_QUEUED || item.state == ItemState.RENDERING)
                                && item.remoteJobId != null && !item.remoteJobId.isEmpty()) {
                            activeRemote.add(item);
                        }
                    }
                }
                for (QueueItem item : activeRemote) {
                    if (shutdownRequested) break;
                    try {
                        RemoteRenderClient.RemoteJobSnapshot snap = RemoteRenderClient.getJob(
                                item.serverUrl, item.serverToken, item.remoteJobId);
                        if (snap == null) {
                            item.state = ItemState.FAILED;
                            item.error = "Remote job disappeared from server queue";
                            item.statusText = "Failed";
                            item.finishedAtMs = System.currentTimeMillis();
                            continue;
                        }
                        applyRemoteSnapshot(item, snap);
                    } catch (IOException ioe) {
                        item.statusText = "Waiting for server (" + ioe.getMessage() + ")";
                    }
                }
                synchronized (lock) {
                    lock.wait(800L);
                }
            } catch (InterruptedException ie) {
                if (shutdownRequested) break;
            } catch (Throwable t) {
                t.printStackTrace();
            }
        }
    }

    private void applyRemoteSnapshot(QueueItem item, RemoteRenderClient.RemoteJobSnapshot snap) {
        if (snap.activeGpu != null && !snap.activeGpu.isEmpty()) item.activeGpu = snap.activeGpu;
        if (snap.activeEncoder != null && !snap.activeEncoder.isEmpty()) item.activeEncoder = snap.activeEncoder;
        if (snap.renderFps > 0f) item.renderFps = snap.renderFps;
        if (snap.progressMax > 0) item.progressTotal = snap.progressMax;
        if (snap.progressValue >= 0) item.progressCur = snap.progressValue;
        item.progressFraction = Math.max(0f, Math.min(1f, snap.progressPercent / 100.0f));

        String st = snap.status != null ? snap.status.toLowerCase(Locale.US) : "queued";
        switch (st) {
            case "queued":
                item.state = ItemState.REMOTE_QUEUED;
                item.statusText = !snap.statusText.isEmpty() ? snap.statusText : "Queued on server";
                break;
            case "rendering":
                item.state = ItemState.RENDERING;
                item.statusText = !snap.statusText.isEmpty() ? snap.statusText : ("Rendering on server (" + snap.progressPercent + "%)");
                break;
            case "completed":
                item.progressFraction = 1f;
                if (item.autoDownload) {
                    item.state = ItemState.DOWNLOADING;
                    item.statusText = "Downloading video from server...";
                    performDownload(item);
                } else {
                    item.state = ItemState.COMPLETED;
                    item.remoteDownloaded = false;
                    item.statusText = "Rendered on server (ready to download)";
                    item.finishedAtMs = System.currentTimeMillis();
                }
                break;
            case "cancelled":
                item.state = ItemState.CANCELLED;
                item.statusText = "Cancelled on server";
                item.finishedAtMs = System.currentTimeMillis();
                break;
            case "failed":
            default:
                item.state = ItemState.FAILED;
                item.error = !snap.error.isEmpty() ? snap.error : "Remote render failed";
                item.statusText = "Remote render failed";
                item.finishedAtMs = System.currentTimeMillis();
                break;
        }
    }

    private void performDownload(QueueItem item) {
        try {
            RemoteRenderClient.downloadJobOutput(
                    item.serverUrl,
                    item.serverToken,
                    item.remoteJobId,
                    item.localOutputFile,
                    (dl, total) -> {
                        item.downloadedBytes = dl;
                        item.downloadTotalBytes = total;
                        if (total > 0) {
                            item.statusText = String.format(Locale.US, "Downloading video... %.0f%%",
                                    Math.min(100f, (dl * 100f) / total));
                        } else {
                            item.statusText = String.format(Locale.US, "Downloading video... %.1f MB",
                                    dl / (1024.0 * 1024.0));
                        }
                    });
            item.remoteDownloaded = true;
            item.state = ItemState.COMPLETED;
            item.progressFraction = 1f;
            item.statusText = "Completed (" + item.localOutputFile.getName() + ")";
            item.finishedAtMs = System.currentTimeMillis();
        } catch (IOException e) {
            item.state = ItemState.FAILED;
            item.error = "Download failed: " + e.getMessage();
            item.statusText = "Download failed";
            item.finishedAtMs = System.currentTimeMillis();
        }
    }
}
