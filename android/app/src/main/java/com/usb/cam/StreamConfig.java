package com.usb.cam;

/** All tunables, presets, and wire-protocol constants in one place. */
public final class StreamConfig {
    private StreamConfig() {}

    /** TCP port used for both USB (`adb reverse tcp:PORT tcp:PORT`) and Wi-Fi LAN. */
    public static final int PORT = 8420;

    /** UDP port for automatic LAN PC discovery. */
    public static final int DISCOVERY_PORT = 8421;

    /** Capture sizes offered in the UI: {width, height}. */
    public static final int[][] SIZES = {
            {640, 480},
            {1280, 720},
            {1920, 1080},
            {2560, 1440},
            {3840, 2160},
    };

    public static final String[] SIZE_LABELS = {
            "480p (640x480)",
            "720p HD (1280x720)",
            "1080p Full HD (1920x1080)",
            "1440p 2K (2560x1440)",
            "2160p 4K (3840x2160)",
    };

    /** Default capture size index into SIZES (1080p). */
    public static final int DEFAULT_SIZE_INDEX = 2;

    /** Codec modes. */
    public static final int CODEC_H264 = 2;
    public static final int CODEC_HEVC = 3;
    public static final int CODEC_JPEG = 1;
    public static final int DEFAULT_CODEC = CODEC_H264;

    /** Quality presets. */
    public static final int QUALITY_STANDARD = 0;
    public static final int QUALITY_HIGH = 1;
    public static final int QUALITY_ULTRA = 2;
    public static final int DEFAULT_QUALITY = QUALITY_HIGH;

    /** Connection transport modes. */
    public static final int CONN_AUTO = 0; // Try USB (127.0.0.1) first, then Wi-Fi
    public static final int CONN_USB = 1;
    public static final int CONN_WIFI = 2;
    public static final int DEFAULT_CONN_MODE = CONN_AUTO;

    /** Orientation modes. */
    public static final int ORIENT_AUTO = 0;
    public static final int ORIENT_LANDSCAPE = 1;
    public static final int ORIENT_PORTRAIT = 2;
    public static final int ORIENT_RAW = 3;
    public static final int DEFAULT_ORIENT = ORIENT_AUTO;

    /** Sharpness / ISP edge enhancement modes. */
    public static final int SHARP_NATURAL = 0;
    public static final int SHARP_CRISP = 1;
    public static final int DEFAULT_SHARP = SHARP_CRISP;

    /**
     * Wire format (little-endian):
     *   u32 payloadLength, then payloadLength bytes.
     *
     * Extended packet (payload[0] == MAGIC_VIDEO = 0x55):
     *   payload[0] = 0x55
     *   payload[1] = codec (1=JPEG, 2=H264, 3=HEVC)
     *   payload[2] = flags:
     *       bit 0       : facing (0=back, 1=front)
     *       bits 1..2   : rotIdx (0=0, 1=90, 2=180, 3=270 deg clockwise)
     *       bit 3 (0x08): codec config (SPS/PPS/VPS)
     *       bit 4 (0x10): keyframe (IDR)
     *   payload[3..] = encoded bytes
     *
     * Metadata packet (payload[0] == MAGIC_META = 0x56):
     *   payload[1..] = UTF-8 JSON string of device state/capabilities.
     *
     * Legacy JPEG packet (payload[0] == 0 or 1):
     *   payload[0] = facing, payload[1..] = JPEG bytes.
     */
    public static final int HEADER_BYTES = 4;
    public static final byte MAGIC_VIDEO = 0x55;
    public static final byte MAGIC_META = 0x56;
    public static final int FLAG_CONFIG = 0x08;
    public static final int FLAG_KEYFRAME = 0x10;

    /** Camera facing ids. */
    public static final int FACING_BACK = 0;
    public static final int FACING_FRONT = 1;

    /** Target JPEG quality based on resolution and quality preset. */
    public static int jpegQualityFor(int width, int height, int qualityPreset) {
        boolean ultraHd = (long) width * height > 1920L * 1080L;
        switch (qualityPreset) {
            case QUALITY_STANDARD:
                return ultraHd ? 76 : 84;
            case QUALITY_ULTRA:
                return ultraHd ? 93 : 97;
            case QUALITY_HIGH:
            default:
                return ultraHd ? 86 : 92;
        }
    }

    /** Target hardware video bitrate (bps) scaled by resolution, fps, codec, and preset. */
    public static int bitrateFor(int width, int height, int fps, int qualityPreset, int codec) {
        double base1080;
        switch (qualityPreset) {
            case QUALITY_STANDARD:
                base1080 = 8_000_000.0;
                break;
            case QUALITY_ULTRA:
                base1080 = 28_000_000.0;
                break;
            case QUALITY_HIGH:
            default:
                base1080 = 16_000_000.0;
                break;
        }
        double pixelScale = ((double) width * height) / (1920.0 * 1080.0);
        // Sub-linear scaling above 1080p, modest floor below 1080p.
        double resFactor = pixelScale >= 1.0
                ? Math.pow(pixelScale, 0.78)
                : Math.max(0.35, Math.pow(pixelScale, 0.70));
        double fpsFactor = fps >= 50 ? 1.40 : 1.0;
        double codecFactor = (codec == CODEC_HEVC) ? 0.75 : 1.0;
        long bps = Math.round(base1080 * resFactor * fpsFactor * codecFactor);
        if (bps < 3_000_000L) bps = 3_000_000L;
        if (bps > 60_000_000L) bps = 60_000_000L;
        return (int) bps;
    }

    public static String codecName(int codec) {
        switch (codec) {
            case CODEC_HEVC: return "HEVC";
            case CODEC_JPEG: return "JPEG";
            case CODEC_H264:
            default: return "H.264";
        }
    }
}
