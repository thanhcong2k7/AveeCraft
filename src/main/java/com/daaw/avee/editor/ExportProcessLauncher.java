package com.daaw.avee.editor;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Shared subprocess runner and stdout progress parser for {@link ExportWorker}
 * and CLI sub-invocations (used by both the desktop render queue and headless server).
 */
public final class ExportProcessLauncher {

    private ExportProcessLauncher() {}

    public interface Listener {
        default void onGpuDetected(String gpu) {}
        default void onEncoderSelected(String encoder) {}
        default void onProgress(int currentFrame, int totalFrames, float fps) {}
        default void onCompleted(String outputPath) {}
        default void onError(String message) {}
    }

    public static final class RunningExport {
        private final Process process;
        private final File cfgFile;
        private final Thread readerThread;
        private volatile boolean cancelled = false;

        RunningExport(Process process, File cfgFile, Thread readerThread) {
            this.process = process;
            this.cfgFile = cfgFile;
            this.readerThread = readerThread;
        }

        public boolean isCancelled() {
            return cancelled;
        }

        public void cancel() {
            cancelled = true;
            Process p = process;
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
            }
        }

        public int await() throws InterruptedException {
            try {
                int rc = process.waitFor();
                readerThread.join(3000L);
                return rc;
            } finally {
                if (cfgFile != null && cfgFile.exists()) {
                    cfgFile.delete();
                }
            }
        }
    }

    public static List<String> buildAppJavaCommand(String mainClass, String standaloneFlag, List<String> extraArgs) {
        String binDir = System.getProperty("java.home") + File.separator + "bin" + File.separator;
        File winJavaw = new File(binDir + "javaw.exe");
        File winJava = new File(binDir + "java.exe");
        File unixJava = new File(binDir + "java");
        File javaExe = winJavaw.isFile() ? winJavaw : (winJava.isFile() ? winJava : (unixJava.isFile() ? unixJava : null));

        List<String> cmd = new ArrayList<>();
        if (javaExe != null) {
            cmd.add(javaExe.getAbsolutePath());
            cmd.add("-cp");
            cmd.add(System.getProperty("java.class.path"));
            cmd.add(mainClass);
        } else {
            String selfCmd = ProcessHandle.current().info().command().orElse(null);
            if (selfCmd == null || !new File(selfCmd).isFile()) {
                throw new IllegalStateException("Neither java executable nor standalone AveeCraft launcher found");
            }
            cmd.add(selfCmd);
            if (standaloneFlag != null && !standaloneFlag.isEmpty()) {
                cmd.add(standaloneFlag);
            }
        }
        if (extraArgs != null) {
            cmd.addAll(extraArgs);
        }
        return cmd;
    }

    public static RunningExport startAsync(ExportConfig cfg, Listener listener) throws Exception {
        File cfgFile = File.createTempFile("avee_export_cfg_", ".properties");
        cfgFile.deleteOnExit();
        cfg.saveTo(cfgFile);

        List<String> extra = new ArrayList<>(1);
        extra.add(cfgFile.getAbsolutePath());
        List<String> cmd = buildAppJavaCommand("com.daaw.avee.editor.ExportWorker", "--export", extra);

        String osLower = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        boolean isWin = osLower.contains("win");
        boolean isMac = osLower.contains("mac");
        boolean linuxHeadless = !isWin && !isMac && isBlank(System.getenv("DISPLAY")) && isBlank(System.getenv("WAYLAND_DISPLAY"));
        if (linuxHeadless) {
            String xvfbRun = findExecutableOnPath("xvfb-run");
            if (xvfbRun != null) {
                List<String> wrapped = new ArrayList<>(cmd.size() + 4);
                wrapped.add(xvfbRun);
                wrapped.add("-a");
                wrapped.add("-s");
                wrapped.add("-screen 0 640x360x24");
                wrapped.addAll(cmd);
                cmd = wrapped;
            }
        }

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        GpuBackend.ProbeResult probe = GpuBackend.probe();
        GpuBackend.GpuPreference eff = GpuBackend.resolveEffectiveGpu(cfg.gpuPreference, probe);
        if (!isWin) {
            if (linuxHeadless && (eff == GpuBackend.GpuPreference.CPU || !hasDriRenderNode())) {
                pb.environment().putIfAbsent("LIBGL_ALWAYS_SOFTWARE", "1");
            }
            if (eff == GpuBackend.GpuPreference.EXTERNAL) {
                pb.environment().put("__NV_PRIME_RENDER_OFFLOAD", "1");
                pb.environment().put("__GLX_VENDOR_LIBRARY_NAME", "nvidia");
            } else if (eff == GpuBackend.GpuPreference.INTEGRATED) {
                pb.environment().put("__GLX_VENDOR_LIBRARY_NAME", "mesa");
                pb.environment().put("DRI_PRIME", "0");
            }
        }

        Process proc = pb.start();
        final String[] lastError = new String[]{""};
        final RunningExport[] handle = new RunningExport[1];

        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.startsWith("GPU ")) {
                        if (listener != null) listener.onGpuDetected(line.substring(4));
                    } else if (line.startsWith("ENCODER ")) {
                        if (listener != null) listener.onEncoderSelected(line.substring(8));
                    } else if (line.startsWith("PROGRESS ")) {
                        String[] parts = line.split("\\s+");
                        if (parts.length >= 4 && listener != null) {
                            try {
                                int cur = Integer.parseInt(parts[1]);
                                int total = Integer.parseInt(parts[2]);
                                float fps = Float.parseFloat(parts[3]);
                                listener.onProgress(cur, total, fps);
                            } catch (NumberFormatException ignored) {}
                        }
                    } else if (line.startsWith("DONE ")) {
                        if (listener != null) listener.onCompleted(line.substring(5));
                    } else if (line.startsWith("ERROR ")) {
                        lastError[0] = line.substring(6);
                        if (listener != null) listener.onError(lastError[0]);
                    }
                }
            } catch (Exception e) {
                lastError[0] = "Worker I/O error: " + e.getMessage();
                if (listener != null && handle[0] != null && !handle[0].isCancelled()) {
                    listener.onError(lastError[0]);
                }
            } finally {
                try {
                    int rc = proc.waitFor();
                    boolean wasCancelled = handle[0] != null && handle[0].isCancelled();
                    if (!wasCancelled && rc != 0 && lastError[0].isEmpty() && listener != null) {
                        listener.onError("Export stopped (exit=" + rc + ")");
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    if (cfgFile.exists()) {
                        cfgFile.delete();
                    }
                }
            }
        }, "AveeExportMonitor");
        reader.setDaemon(true);
        handle[0] = new RunningExport(proc, cfgFile, reader);
        reader.start();
        return handle[0];
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String findExecutableOnPath(String name) {
        String path = System.getenv("PATH");
        if (path != null && !path.isEmpty()) {
            for (String dir : path.split(File.pathSeparator)) {
                if (dir == null || dir.isEmpty()) continue;
                File f = new File(dir, name);
                if (f.isFile() && f.canExecute()) {
                    return f.getAbsolutePath();
                }
            }
        }
        for (String fallback : new String[]{"/usr/bin/" + name, "/usr/local/bin/" + name}) {
            File f = new File(fallback);
            if (f.isFile() && f.canExecute()) {
                return f.getAbsolutePath();
            }
        }
        return null;
    }

    private static boolean hasDriRenderNode() {
        File dri = new File("/dev/dri");
        if (!dri.isDirectory()) return false;
        File[] nodes = dri.listFiles();
        if (nodes == null) return false;
        for (File n : nodes) {
            String nm = n.getName();
            if (nm.startsWith("renderD") || nm.startsWith("card")) {
                return true;
            }
        }
        return false;
    }
}
