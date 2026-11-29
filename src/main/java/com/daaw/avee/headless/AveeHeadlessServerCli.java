package com.daaw.avee.headless;

import com.daaw.avee.editor.GpuBackend;
import java.io.File;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;

/**
 * Zero-GUI CLI entrypoint for AveeCraft's HTTP Headless Render Server.
 * Invoked via {@code AveeCraft --server} or {@code ./gradlew runServer}.
 */
public class AveeHeadlessServerCli {

    public static final class ServerConfig {
        public String host = AveeHeadlessServer.DEFAULT_HOST;
        public int port = AveeHeadlessServer.DEFAULT_PORT;
        public File jobsDir = AveeHeadlessServer.defaultJobsDir();
        public GpuBackend.GpuPreference gpuPreference = GpuBackend.GpuPreference.AUTO;
        public String authToken = "";
        public boolean help = false;
    }

    public static ServerConfig parseArgs(String[] args) {
        ServerConfig cfg = new ServerConfig();
        if (args == null) return cfg;

        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if ("-h".equals(a) || "--help".equals(a)) {
                cfg.help = true;
                return cfg;
            } else if ("-p".equals(a) || "--port".equals(a)) {
                String val = requireArgValue(args, ++i, a);
                try {
                    int p = Integer.parseInt(val.trim());
                    if (p < 0 || p > 65535) {
                        throw new IllegalArgumentException("Port out of range (0..65535): " + p);
                    }
                    cfg.port = p;
                } catch (NumberFormatException nfe) {
                    throw new IllegalArgumentException("Invalid port: " + val);
                }
            } else if ("--host".equals(a)) {
                cfg.host = requireArgValue(args, ++i, a).trim();
                if (cfg.host.isEmpty()) {
                    throw new IllegalArgumentException("--host requires a non-empty address");
                }
            } else if ("--jobs-dir".equals(a)) {
                cfg.jobsDir = new File(requireArgValue(args, ++i, a).trim());
            } else if ("--gpu".equals(a)) {
                String val = requireArgValue(args, ++i, a).trim().toLowerCase(Locale.US);
                switch (val) {
                    case "auto": cfg.gpuPreference = GpuBackend.GpuPreference.AUTO; break;
                    case "integrated": cfg.gpuPreference = GpuBackend.GpuPreference.INTEGRATED; break;
                    case "external": cfg.gpuPreference = GpuBackend.GpuPreference.EXTERNAL; break;
                    case "cpu": cfg.gpuPreference = GpuBackend.GpuPreference.CPU; break;
                    default: throw new IllegalArgumentException("Unknown --gpu mode '" + val + "' (expected auto|integrated|external|cpu)");
                }
            } else if ("--token".equals(a)) {
                cfg.authToken = requireArgValue(args, ++i, a);
            } else {
                throw new IllegalArgumentException("Unknown option: " + a);
            }
        }
        return cfg;
    }

    private static String requireArgValue(String[] args, int idx, String flag) {
        if (idx >= args.length || args[idx] == null) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[idx];
    }

    public static void printUsage() {
        System.out.println("AveeCraft Headless Render Server CLI");
        System.out.println("Usage:");
        System.out.println("  AveeCraft --server [options]");
        System.out.println("  ./gradlew runServer --args=\"[options]\"");
        System.out.println();
        System.out.println("Options:");
        System.out.println("  -p, --port <0..65535>     HTTP listen port (default: 8080; 0 picks an ephemeral port)");
        System.out.println("      --host <address>      Bind address (default: 0.0.0.0)");
        System.out.println("      --jobs-dir <path>     Directory for queued jobs & outputs (default: ~/.aveecraft/render_server/jobs)");
        System.out.println("      --gpu <mode>          Default GPU backend: auto | integrated | external | cpu (default: auto)");
        System.out.println("      --token <secret>      Optional Bearer/X-Auth-Token required for /api/* requests");
        System.out.println("  -h, --help                Show this help and exit");
        System.out.println();
        System.out.println("Example cURL job submission:");
        System.out.println("  curl -F \"viz=@template.viz\" -F \"audio=@song.mp3\" -F \"width=1920\" -F \"height=1080\" -F \"fps=60\" http://127.0.0.1:8080/api/jobs");
    }

    public static void main(String[] args) throws Exception {
        ServerConfig cfg;
        try {
            cfg = parseArgs(args);
        } catch (IllegalArgumentException e) {
            System.err.println("Error: " + e.getMessage());
            System.err.println("Run with --help for usage.");
            System.exit(2);
            return;
        }
        if (cfg.help) {
            printUsage();
            return;
        }

        final AveeHeadlessServer server = new AveeHeadlessServer(
                cfg.host, cfg.port, cfg.jobsDir, cfg.gpuPreference, cfg.authToken);
        server.start();

        int boundPort = server.getBoundPort();
        System.out.println("AveeCraft Headless Render Server listening on " + cfg.host + ":" + boundPort);
        System.out.println("  Jobs dir : " + server.getJobsRootDir().getAbsolutePath());
        System.out.println("  GPU mode : " + cfg.gpuPreference.name());
        if (!cfg.authToken.isEmpty()) {
            System.out.println("  Auth     : enabled (Bearer / X-Auth-Token)");
        }
        for (String url : server.getLocalUrls()) {
            System.out.println("  URL      : " + url);
        }
        System.out.println("SERVER_READY port=" + boundPort);
        System.out.flush();

        final CountDownLatch stopLatch = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.close();
            stopLatch.countDown();
        }, "AveeHeadlessServerShutdown"));

        stopLatch.await();
    }
}
