package com.dfdyz.dpiano.client.audio;

import com.dfdyz.dpiano.common.component.SurgeEdit;
import com.dfdyz.dpiano.common.network.SurgeWaveCache;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Strip file metadata and scripts on the importing client. Only normalized mono PCM is shared. */
public final class SurgeWaveImport {
    private static final int MAX_FILE = 3 * 1024 * 1024;

    private SurgeWaveImport() {}

    public static SurgeEdit read(Path file, int scene, int osc) throws IOException {
        byte[] bytes;
        try (var input = Files.newInputStream(file)) {
            bytes = input.readNBytes(MAX_FILE + 1);
        }
        if (bytes.length < 12 || bytes.length > MAX_FILE) throw new IOException("Invalid Surge wavetable size");
        ByteBuffer data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        String hash = switch (tag(data)) {
            case "vawt" -> wt(data);
            case "RIFF" -> wav(data);
            default -> throw new IOException("Expected a Surge .wt or mono .wav file");
        };
        return SurgeEdit.pcmWavetable(scene, osc, hash);
    }

    private static String tag(ByteBuffer data) {
        byte[] name = new byte[4];
        data.get(name);
        return new String(name, StandardCharsets.US_ASCII);
    }

    private static String wt(ByteBuffer data) throws IOException {
        int size = data.getInt();
        int frames = Short.toUnsignedInt(data.getShort());
        int flags = Short.toUnsignedInt(data.getShort());
        int width = (flags & 4) == 0 ? 4 : 2;
        if (size < 32 || size > 2048 || frames < 1 || frames > 256 || size * frames * width > data.remaining()) {
            throw new IOException("Invalid Surge WT dimensions");
        }
        data.limit(data.position() + size * frames * width);
        return pcm(data, width, size, (flags & 8) == 0 ? 16384 : 32768);
    }

    private static String wav(ByteBuffer data) throws IOException {
        int length = data.getInt();
        if (length < 4 || length > data.remaining() || !tag(data).equals("WAVE")) throw new IOException("Invalid RIFF header");
        data.limit(length + 8);
        ByteBuffer samples = null;
        int width = 0, size = 0;
        while (data.remaining() >= 8) {
            String tag = tag(data);
            int bytes = data.getInt();
            if (bytes < 0 || bytes > data.remaining()) throw new IOException("Invalid WAV chunk size");
            ByteBuffer chunk = data.slice(data.position(), bytes).order(ByteOrder.LITTLE_ENDIAN);
            switch (tag) {
                case "fmt " -> {
                    if (bytes < 16 || chunk.getShort(2) != 1) throw new IOException("Expected mono WAV");
                    int format = chunk.getShort(0), bits = chunk.getShort(14);
                    if (!(format == 1 && bits == 16 || format == 3 && bits == 32)) {
                        throw new IOException("Expected PCM16 or float32 WAV");
                    }
                    width = bits / 8;
                }
                case "srge" -> {
                    if (bytes >= 8) size = chunk.getInt(4);
                }
                case "clm " -> {
                    if (bytes >= 4 && bytes <= 1024) {
                        String marker = StandardCharsets.US_ASCII.decode(chunk).toString();
                        if (marker.startsWith("<!>")) {
                            String number = marker.substring(3).split(" ", 2)[0];
                            if (number.matches("[0-9]{1,4}")) size = Integer.parseInt(number);
                        }
                    }
                }
                case "data" -> samples = chunk;
            }
            data.position(data.position() + bytes);
            if ((bytes & 1) != 0 && data.hasRemaining()) data.get();
        }
        if (width == 0 || samples == null) throw new IOException("Missing WAV format or samples");
        if (size == 0) size = Math.min(2048, samples.remaining() / width);
        return pcm(samples, width, size, 32768);
    }

    private static String pcm(ByteBuffer data, int width, int size, float scale) throws IOException {
        int count = data.remaining() / width;
        if (data.remaining() % width != 0 || count < 32 || count > 2048 * 256) throw new IOException("Invalid PCM length");
        float[] samples = new float[count];
        for (int i = 0; i < count; i++) samples[i] = width == 4 ? data.getFloat() : data.getShort() / scale;
        return SurgeWaveCache.put(size, samples);
    }
}
