package io.github.mangi.livegun;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Motion Photo（小米 / 三星 / Google 运动照片）解析。
 * 结构：JPEG/HEIF 文件尾部内嵌一整个 MP4，位置由 XMP 里
 * Container:Directory 中 Semantic="MotionPhoto" 的 Item 描述：
 *     videoOffset = fileSize - Item:Padding - Item:Length
 */
public final class MotionPhoto {

    public static final class Emb {
        public final long offset;
        public final long length;

        Emb(long offset, long length) {
            this.offset = offset;
            this.length = length;
        }
    }

    private MotionPhoto() {
    }

    /** 找出内嵌视频位置；不是运动照片返回 null。 */
    public static Emb find(File f) {
        long size = f.length();
        if (size < 1024) return null;

        byte[] head;
        try {
            head = readHead(f, 128 * 1024);
            if (!containsAscii(head, "MotionPhoto")) {
                head = readHead(f, 2 * 1024 * 1024);
                if (!containsAscii(head, "MotionPhoto")) return null;
            }
        } catch (IOException e) {
            return null;
        }

        String xmp = extractXmp(head);
        if (xmp == null) return null;

        Matcher m = Pattern.compile("<Container:Item\\b[^>]*/>", Pattern.DOTALL).matcher(xmp);
        long len = -1;
        long pad = 0;
        while (m.find()) {
            String tag = m.group();
            String sem = attr(tag, "Item:Semantic");
            if (sem == null || !"MotionPhoto".equals(sem)) continue;
            long l = attrLong(tag, "Item:Length", -1);
            long p = attrLong(tag, "Item:Padding", 0);
            if (l > 0) {
                len = l;
                pad = p;
            }
        }
        if (len <= 0 || len > size) {
            // XMP 里没有长度时，退化为从尾部扫 ftyp
            return scanFtyp(f, size);
        }

        long off = size - pad - len;
        if (off < 0) return null;
        if (!looksLikeBox(f, off)) {
            // 允许几字节对齐误差
            for (long d = 1; d <= 1024 && off - d >= 0; d++) {
                if (looksLikeBox(f, off - d)) return new Emb(off - d, size - (off - d));
                if (looksLikeBox(f, off + d)) return new Emb(off + d, size - (off + d));
            }
            return null;
        }
        return new Emb(off, len);
    }

    /** 把内嵌视频切出来到 dst。 */
    public static void extract(File src, Emb e, File dst) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(src, "r");
             FileOutputStream out = new FileOutputStream(dst)) {
            raf.seek(e.offset);
            byte[] buf = new byte[256 * 1024];
            long remain = e.length;
            while (remain > 0) {
                int n = raf.read(buf, 0, (int) Math.min(buf.length, remain));
                if (n < 0) break;
                out.write(buf, 0, n);
                remain -= n;
            }
        }
    }

    // ───────────────────────── helpers ─────────────────────────

    private static byte[] readHead(File f, int n) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            int len = (int) Math.min(n, f.length());
            byte[] b = new byte[len];
            raf.readFully(b);
            return b;
        }
    }

    private static boolean containsAscii(byte[] hay, String needle) {
        byte[] pat = needle.getBytes(StandardCharsets.ISO_8859_1);
        outer:
        for (int i = 0; i + pat.length <= hay.length; i++) {
            for (int j = 0; j < pat.length; j++) {
                if (hay[i + j] != pat[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    private static String extractXmp(byte[] d) {
        String s = new String(d, StandardCharsets.ISO_8859_1);
        int i = s.indexOf("<x:xmpmeta");
        if (i < 0) {
            i = s.indexOf("<rdf:RDF");
            if (i < 0) return null;
            int j = s.indexOf("</rdf:RDF>", i);
            return j < 0 ? null : s.substring(i, j + 10);
        }
        int j = s.indexOf("</x:xmpmeta>", i);
        return j < 0 ? null : s.substring(i, j + 12);
    }

    private static String attr(String tag, String name) {
        Matcher m = Pattern
                .compile(Pattern.quote(name) + "\\s*=\\s*\"([^\"]*)\"")
                .matcher(tag);
        return m.find() ? m.group(1) : null;
    }

    private static long attrLong(String tag, String name, long def) {
        String v = attr(tag, name);
        if (v == null) return def;
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static boolean looksLikeBox(File f, long off) {
        if (off < 0 || off + 8 > f.length()) return false;
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(off);
            byte[] b = new byte[8];
            raf.readFully(b);
            String type = new String(b, 4, 4, StandardCharsets.ISO_8859_1);
            return type.equals("ftyp") || type.equals("moov")
                    || type.equals("mdat") || type.equals("wide")
                    || type.equals("free");
        } catch (IOException e) {
            return false;
        }
    }

    private static Emb scanFtyp(File f, long size) {
        long window = Math.min(size, 24L * 1024 * 1024);
        byte[] buf = new byte[(int) window];
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(size - window);
            raf.readFully(buf);
        } catch (IOException e) {
            return null;
        }
        long best = -1;
        for (int i = 4; i + 4 <= buf.length; i++) {
            if (buf[i] == 'f' && buf[i + 1] == 't' && buf[i + 2] == 'y'
                    && buf[i + 3] == 'p') {
                int boxStart = i - 4;
                if (boxStart >= 0) {
                    long sz = ((buf[boxStart] & 0xffL) << 24)
                            | ((buf[boxStart + 1] & 0xffL) << 16)
                            | ((buf[boxStart + 2] & 0xffL) << 8)
                            | (buf[boxStart + 3] & 0xffL);
                    if (sz >= 8 && sz <= 64) {
                        best = size - window + boxStart;
                    }
                }
            }
        }
        return best < 0 ? null : new Emb(best, size - best);
    }
}
