package io.github.mangi.livegun;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * 用 MediaExtractor + MediaCodec 顺序解码视频，逐帧产出 Bitmap。
 * 走 MediaCodec 的原生 YUV 输出（getOutputImage），自己转 RGB。
 * 不用 ImageReader / Surface —— 部分机型上那条路拿到的是错位像素。
 */
public final class FrameDecoder {

    private static final String TAG = "LiveGun";

    public interface Listener {
        /**
         * 每解出一帧回调一次（在解码线程）。
         *
         * @param index 已产出帧序号（0 起）
         * @param total 预估总帧数
         * @param ptsUs 该帧的显示时间戳（微秒）
         * @return false 表示中止解码
         */
        boolean onFrame(int index, int total, long ptsUs, Bitmap bmp);
    }

    private FrameDecoder() {
    }

    /** 预扫描：返回 [帧数, 最后一帧时间戳us]，用于进度显示。 */
    public static int[] probe(File video) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(video.getAbsolutePath());
            int track = selectVideoTrack(ex);
            if (track < 0) return new int[]{0, 0};
            ex.selectTrack(track);
            int count = 0;
            long lastPts = 0;
            while (true) {
                if (ex.getSampleTime() < 0) break;
                lastPts = ex.getSampleTime();
                count++;
                if (!ex.advance()) break;
            }
            return new int[]{count, (int) lastPts};
        } catch (IOException e) {
            return new int[]{0, 0};
        } finally {
            ex.release();
        }
    }

    public static int decode(File video, Listener listener) throws IOException {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec codec = null;
        try {
            ex.setDataSource(video.getAbsolutePath());
            int track = selectVideoTrack(ex);
            if (track < 0) throw new IOException("没有视频轨道");
            ex.selectTrack(track);

            MediaFormat fmt = ex.getTrackFormat(track);
            String mime = fmt.getString(MediaFormat.KEY_MIME);
            int rotation = 0;
            if (fmt.containsKey(MediaFormat.KEY_ROTATION)) {
                rotation = fmt.getInteger(MediaFormat.KEY_ROTATION);
            }

            // 有限范围(tv)必须拉伸到 0-255，否则整张图发灰泛白
            boolean limited = isLimitedRange(fmt);
            boolean bt709 = isBt709(fmt);

            int total = probe(video)[0];
            if (total <= 0) total = 1;

            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(fmt, null, null, 0);
            codec.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;
            int produced = 0;

            while (!outputDone) {
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer ib = codec.getInputBuffer(inIdx);
                        int sz = ib == null ? -1 : ex.readSampleData(ib, 0);
                        if (sz < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sz, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }

                int outIdx;
                try {
                    outIdx = codec.dequeueOutputBuffer(info, 10000);
                } catch (IllegalStateException e) {
                    Log.w(TAG, "dequeueOutputBuffer: " + e.getMessage());
                    break;
                }

                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    continue;
                }
                if (outIdx < 0) {
                    continue;
                }

                boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                if (!eos && info.size > 0) {
                    Image img = null;
                    try {
                        img = codec.getOutputImage(outIdx);
                    } catch (Exception e) {
                        Log.w(TAG, "getOutputImage: " + e.getMessage());
                    }
                    if (img != null) {
                        Bitmap bmp = null;
                        try {
                            bmp = yuvToBitmap(img, limited, bt709);
                        } catch (Exception e) {
                            Log.w(TAG, "yuvToBitmap: " + e.getMessage());
                        } finally {
                            img.close();
                        }
                        if (bmp != null) {
                            if (rotation != 0) {
                                Matrix mtx = new Matrix();
                                mtx.postRotate(rotation);
                                Bitmap rotated = Bitmap.createBitmap(bmp, 0, 0,
                                        bmp.getWidth(), bmp.getHeight(), mtx, true);
                                if (rotated != bmp) bmp.recycle();
                                bmp = rotated;
                            }
                            boolean go = listener.onFrame(produced, total,
                                    info.presentationTimeUs, bmp);
                            bmp.recycle();
                            produced++;
                            if (!go) {
                                codec.releaseOutputBuffer(outIdx, false);
                                break;
                            }
                        }
                    }
                }

                codec.releaseOutputBuffer(outIdx, false);
                if (eos) outputDone = true;
            }
            return produced;
        } finally {
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Exception ignored) {
                }
                try {
                    codec.release();
                } catch (Exception ignored) {
                }
            }
            ex.release();
        }
    }

    /**
     * YUV_420_888（8bit）转 Bitmap。
     * 关键点两个：
     *  1. tv/limited range（Y 16-235、UV 16-240）必须拉伸到 0-255，否则泛白；
     *  2. 色彩矩阵按 color-space 选 BT.601 / BT.709 / BT.2020，用错会偏色。
     */
    private static Bitmap yuvToBitmap(Image img, boolean limited, boolean bt709) {
        int w = img.getWidth();
        int h = img.getHeight();
        Image.Plane[] planes = img.getPlanes();
        ByteBuffer yB = planes[0].getBuffer();
        ByteBuffer uB = planes[1].getBuffer();
        ByteBuffer vB = planes[2].getBuffer();
        int yRow = planes[0].getRowStride();
        int uRow = planes[1].getRowStride();
        int vRow = planes[2].getRowStride();
        int uPix = planes[1].getPixelStride();
        int vPix = planes[2].getPixelStride();

        byte[] yData = new byte[yB.capacity()];
        yB.clear();
        yB.get(yData);
        byte[] uData = new byte[uB.capacity()];
        uB.clear();
        uB.get(uData);
        byte[] vData = new byte[vB.capacity()];
        vB.clear();
        vB.get(vData);

        // 系数
        float rv, gu, gv, bu;
        if (bt709) {
            rv = 1.5748f;
            gu = -0.1873f;
            gv = -0.4681f;
            bu = 1.8556f;
        } else {
            rv = 1.402f;
            gu = -0.344136f;
            gv = -0.714136f;
            bu = 1.772f;
        }

        int[] argb = new int[w * h];
        for (int y = 0; y < h; y++) {
            int yOff = y * yRow;
            int uvRow = y >> 1;
            for (int x = 0; x < w; x++) {
                int yi = yOff + x;
                if (yi >= yData.length) break;
                int ci = uvRow * uRow + (x >> 1) * uPix;
                int cj = uvRow * vRow + (x >> 1) * vPix;

                int Y = yData[yi] & 0xff;
                int U = ci < uData.length ? (uData[ci] & 0xff) : 128;
                int V = cj < vData.length ? (vData[cj] & 0xff) : 128;

                if (limited) {
                    Y = ((Y - 16) * 255) / 219;
                    U = 128 + ((U - 128) * 255) / 224;
                    V = 128 + ((V - 128) * 255) / 224;
                }
                Y = clamp(Y);
                U = clamp(U);
                V = clamp(V);

                int du = U - 128;
                int dv = V - 128;
                int r = Math.round(Y + rv * dv);
                int g = Math.round(Y + gu * du + gv * dv);
                int b = Math.round(Y + bu * du);
                argb[y * w + x] = 0xff000000
                        | (clamp(r) << 16) | (clamp(g) << 8) | clamp(b);
            }
        }
        return Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888);
    }

    /** color-range 缺失时按 tv 处理 —— 相机视频绝大多数是 tv。 */
    private static boolean isLimitedRange(MediaFormat fmt) {
        try {
            if (fmt.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                int r = fmt.getInteger(MediaFormat.KEY_COLOR_RANGE);
                return r != MediaFormat.COLOR_RANGE_FULL;
            }
        } catch (Exception ignored) {
        }
        return true;
    }

    /** 默认 BT.601；明确标了 bt709 / bt2020 才换矩阵。 */
    private static boolean isBt709(MediaFormat fmt) {
        try {
            if (fmt.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                int s = fmt.getInteger(MediaFormat.KEY_COLOR_STANDARD);
                return s == MediaFormat.COLOR_STANDARD_BT709
                        || s == 6;   // COLOR_STANDARD_BT2020
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    private static int selectVideoTrack(MediaExtractor ex) {
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("video/")) return i;
        }
        return -1;
    }
}
