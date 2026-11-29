package com.daaw.avee.headless;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

public class MultipartStreamReader {
    public interface PartHandler {
        OutputStream openPart(String fieldName, String fileName, String contentType) throws IOException;
        void closePart(String fieldName, String fileName, OutputStream out) throws IOException;
    }

    public static void parse(InputStream in, String boundary, PartHandler handler) throws IOException {
        byte[] firstBoundary = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        byte[] nextBoundary = ("\r\n--" + boundary).getBytes(StandardCharsets.ISO_8859_1);

        byte[] buf = new byte[65536];
        int len = 0;

        while (true) {
            int idx = indexOf(buf, 0, len, firstBoundary);
            if (idx >= 0) {
                int after = idx + firstBoundary.length;
                while (len - after < 2) {
                    int r = in.read(buf, len, buf.length - len);
                    if (r < 0) throw new IOException("Unexpected EOF after initial boundary");
                    len += r;
                }
                if (buf[after] == '-' && buf[after + 1] == '-') {
                    return;
                }
                if (buf[after] == '\r' && buf[after + 1] == '\n') {
                    int shift = after + 2;
                    System.arraycopy(buf, shift, buf, 0, len - shift);
                    len -= shift;
                    break;
                }
                int shift = idx + 1;
                System.arraycopy(buf, shift, buf, 0, len - shift);
                len -= shift;
                continue;
            }
            int keep = Math.min(len, firstBoundary.length - 1);
            if (keep > 0) {
                System.arraycopy(buf, len - keep, buf, 0, keep);
            }
            len = keep;
            int r = in.read(buf, len, buf.length - len);
            if (r < 0) throw new IOException("Multipart boundary not found");
            len += r;
        }

        while (true) {
            byte[] headerEnd = new byte[] {'\r', '\n', '\r', '\n'};
            int hdrIdx;
            while ((hdrIdx = indexOf(buf, 0, len, headerEnd)) < 0) {
                if (len >= buf.length) {
                    throw new IOException("Multipart part headers too large");
                }
                int r = in.read(buf, len, buf.length - len);
                if (r < 0) throw new IOException("Unexpected EOF in part headers");
                len += r;
            }

            String hdrBlock = new String(buf, 0, hdrIdx, StandardCharsets.UTF_8);
            int bodyStart = hdrIdx + 4;
            System.arraycopy(buf, bodyStart, buf, 0, len - bodyStart);
            len -= bodyStart;

            String fieldName = null;
            String fileName = null;
            String contentType = "application/octet-stream";
            for (String line : hdrBlock.split("\r\n")) {
                int colon = line.indexOf(':');
                if (colon <= 0) continue;
                String k = line.substring(0, colon).trim().toLowerCase();
                String v = line.substring(colon + 1).trim();
                if ("content-disposition".equals(k)) {
                    fieldName = extractParam(v, "name");
                    fileName = extractParam(v, "filename");
                } else if ("content-type".equals(k)) {
                    contentType = v;
                }
            }

            OutputStream partOut = handler.openPart(fieldName, fileName, contentType);
            boolean lastPart = false;
            try {
                while (true) {
                    int mIdx = indexOf(buf, 0, len, nextBoundary);
                    if (mIdx >= 0) {
                        int after = mIdx + nextBoundary.length;
                        while (len - after < 2) {
                            if (len >= buf.length) {
                                if (mIdx > 0) {
                                    partOut.write(buf, 0, mIdx);
                                    System.arraycopy(buf, mIdx, buf, 0, len - mIdx);
                                    len -= mIdx;
                                    mIdx = 0;
                                    after = nextBoundary.length;
                                } else {
                                    throw new IOException("Buffer overflow reading boundary suffix");
                                }
                            }
                            int r = in.read(buf, len, buf.length - len);
                            if (r < 0) throw new IOException("Unexpected EOF after boundary");
                            len += r;
                        }
                        if (buf[after] == '-' && buf[after + 1] == '-') {
                            if (mIdx > 0) partOut.write(buf, 0, mIdx);
                            lastPart = true;
                            break;
                        } else if (buf[after] == '\r' && buf[after + 1] == '\n') {
                            if (mIdx > 0) partOut.write(buf, 0, mIdx);
                            int shift = after + 2;
                            System.arraycopy(buf, shift, buf, 0, len - shift);
                            len -= shift;
                            break;
                        } else {
                            partOut.write(buf, 0, mIdx + 1);
                            int shift = mIdx + 1;
                            System.arraycopy(buf, shift, buf, 0, len - shift);
                            len -= shift;
                            continue;
                        }
                    }

                    int safeFlush = len - (nextBoundary.length - 1);
                    if (safeFlush > 0) {
                        partOut.write(buf, 0, safeFlush);
                        System.arraycopy(buf, safeFlush, buf, 0, len - safeFlush);
                        len -= safeFlush;
                    }
                    int r = in.read(buf, len, buf.length - len);
                    if (r < 0) {
                        throw new IOException("Unexpected EOF while reading multipart body");
                    }
                    len += r;
                }
            } finally {
                handler.closePart(fieldName, fileName, partOut);
            }

            if (lastPart) {
                return;
            }
        }
    }

    private static int indexOf(byte[] hay, int from, int len, byte[] needle) {
        int max = len - needle.length;
        byte first = needle[0];
        for (int i = from; i <= max; i++) {
            if (hay[i] != first) continue;
            boolean match = true;
            for (int j = 1; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) {
                    match = false;
                    break;
                }
            }
            if (match) return i;
        }
        return -1;
    }

    private static String extractParam(String headerVal, String paramName) {
        String[] parts = headerVal.split(";");
        for (String p : parts) {
            String t = p.trim();
            int eq = t.indexOf('=');
            if (eq > 0 && t.substring(0, eq).trim().equalsIgnoreCase(paramName)) {
                String val = t.substring(eq + 1).trim();
                if (val.length() >= 2 && val.startsWith("\"") && val.endsWith("\"")) {
                    val = val.substring(1, val.length() - 1);
                }
                return val;
            }
        }
        return null;
    }
}
