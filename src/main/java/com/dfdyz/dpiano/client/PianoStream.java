package com.dfdyz.dpiano.client;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.audio.DussekSynth;
import com.dfdyz.dpiano.audio.DussekSynth.Tone;
import net.minecraft.client.sounds.AudioStream;
import javax.sound.sampled.AudioFormat;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.locks.LockSupport;
import static com.dfdyz.dpiano.audio.PianoSynth.*;

final class PianoStream implements AudioStream {
    // Minecraft allocates at most eight streaming channels. Limit concurrent builds too.
    static final int MAX_ENGINES = 8;
    private static final Semaphore ENGINES = new Semaphore(MAX_ENGINES);
    // Two 4 ms renders per OpenAL buffer. Four buffers on each side of the queue.
    private static final int FRAMES = RATE / 250;
    private static final float OUTPUT_GAIN = 2.81838f; // +9 dB before soft limiting
    private static final long RENDER_NS = FRAMES * 1_000_000_000L / RATE;
    private record Event(long time, int status, int key, int value) {}
    // Each switch gets its own queue so an outgoing engine cannot consume new notes.
    private record Input(Tone tone, ArrayBlockingQueue<Event> events) {
        Input(Tone tone) { this(tone, new ArrayBlockingQueue<>(1024)); }
    }
    private volatile Input input;
    private volatile Input loaded;
    private final AudioFormat format;
    private final ByteBuffer[] ring = new ByteBuffer[4];
    private final ByteBuffer output;
    private final Thread worker;
    private volatile long written, read;
    volatile boolean closed;
    volatile boolean ready;
    volatile boolean lidOpen;
    volatile boolean loadedLidOpen;
    volatile String failure;
    private final boolean[] audible = new boolean[ring.length];
    volatile long audibleReads;
    volatile int underruns;
    private long nextTime;

    PianoStream(boolean stereo, Tone tone, boolean lidOpen) {
        this.lidOpen = lidOpen;
        input = new Input(tone);
        format = new AudioFormat(RATE, 16, stereo ? 2 : 1, true, false);
        int bytes = FRAMES * 2 * format.getFrameSize();
        output = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
        for (int i = 0; i < ring.length; i++) {
            ring[i] = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
        }
        worker = Thread.ofPlatform().daemon().name("Dussek synthesis").start(this::run);
    }

    boolean select(Tone tone) {
        if (input.tone == tone) return false;
        input = new Input(tone);
        LockSupport.unpark(worker);
        return true;
    }

    Tone loadedTone() {
        Input current = loaded;
        return current != null && current == input ? current.tone : null;
    }

    void enqueue(long time, int status, int key, int value) {
        if (closed) return;
        var events = input.events;
        if (!events.offer(new Event(time, status, key, value))) {
            events.clear();
            events.offer(new Event(System.nanoTime(), 0xb0, 123, 0));
        }
    }

    private void run() {
        if (!ENGINES.tryAcquire()) {
            failure = "Piano channel limit";
            closed = true;
            return;
        }
        try {
            while (!closed) synthesize(input);
        } finally {
            closed = true;
            ENGINES.release();
        }
    }

    boolean terminated() { return !worker.isAlive(); }

    private void synthesize(Input current) {
        boolean initialLid = lidOpen;
        try (var synth = new DussekSynth(current.tone, initialLid)) {
            loadedLidOpen = initialLid;
            loaded = current;
            nextTime = 0;
            while (!closed && current == input) {
                // Channel.updateStream may consume all four buffers in a single call.
                if (written - read >= ring.length) {
                    LockSupport.park();
                    continue;
                }
                loadedLidOpen = synth.updateLid(lidOpen);
                int slot = (int) (written % ring.length);
                ByteBuffer chunk = ring[slot].clear();
                audible[slot] = false;
                // Map the preceding input window onto this chunk, preserving sub-block timing.
                long now = System.nanoTime();
                if (nextTime == 0 || now - nextTime > 50_000_000L && current.events.isEmpty()) {
                    Event first = current.events.peek();
                    nextTime = first == null ? now : Math.min(now, first.time);
                } else if (ready && nextTime > now) {
                    nextTime = now - 2 * RENDER_NS;
                }
                for (int block = 0; block < 2; block++) {
                    audible[slot] |= render(synth, chunk, current.events);
                    nextTime += RENDER_NS;
                }
                chunk.flip();
                written++;
                if (written == ring.length) ready = true;
            }
        } catch (Exception | LinkageError e) {
            DussekPiano.LOGGER.error("Dussek synthesis failed for {}", current.tone, e);
            failure = e.getMessage() == null ? e.toString() : e.getMessage();
            closed = true;
        }
    }

    private boolean render(DussekSynth synth, ByteBuffer chunk, ArrayBlockingQueue<Event> events) {
        int offset = 0;
        for (int n = 0; n < MAX_EVENTS; n++) {
            Event event = events.peek();
            if (event == null) break;
            long frame = (event.time - nextTime) * RATE / 1_000_000_000L;
            if (frame >= FRAMES) break;
            if (events.poll() != event) {
                synth.midi(offset, 0xb0, 123, 0);
                break;
            }
            offset = (int) Math.max(offset, frame);
            synth.midi(offset, event.status, event.key, event.value);
        }
        ByteBuffer pcm = synth.render(FRAMES);
        float peak = 0;
        while (pcm.hasRemaining()) {
            float l = pcm.getFloat();
            float r = pcm.getFloat();
            peak = Math.max(peak, Math.max(Math.abs(l), Math.abs(r)));
            if (format.getChannels() == 2) chunk.putShort(sample(l)).putShort(sample(r));
            else chunk.putShort(sample((l + r) * 0.5f));
        }
        return peak > 0.0001f;
    }

    private static short sample(float v) {
        v *= OUTPUT_GAIN;
        float excess = Math.abs(v) - 0.8f;
        if (excess > 0) {
            v = Math.copySign(0.8f + excess / (1f + 5.5f * excess), v);
        }
        return (short) Math.round(v * 32768f);
    }

    @Override public AudioFormat getFormat() { return format; }

    // OpenAL copies this buffer synchronously before calling read again.
    @Override public ByteBuffer read(int maxBytes) {
        output.clear();
        output.limit(Math.min(maxBytes, output.capacity()) / format.getFrameSize() * format.getFrameSize());
        if (read < written) {
            int slot = (int) (read % ring.length);
            ByteBuffer chunk = ring[slot];
            int bytes = Math.min(chunk.remaining(), output.remaining());
            output.put(0, chunk, chunk.position(), bytes).position(bytes);
            chunk.position(chunk.position() + bytes);
            if (!chunk.hasRemaining()) {
                if (audible[slot]) audibleReads++;
                read++;
                LockSupport.unpark(worker);
            }
        } else {
            underruns++;
            while (output.hasRemaining()) output.putShort((short) 0);
        }
        return output.flip();
    }

    @Override public void close() {
        closed = true;
        LockSupport.unpark(worker);
    }
}
