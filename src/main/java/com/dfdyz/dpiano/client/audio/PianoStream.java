package com.dfdyz.dpiano.client.audio;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.common.component.PianoSettings;
import com.dfdyz.dpiano.common.component.Tone;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.locks.LockSupport;
import javax.sound.sampled.AudioFormat;
import net.minecraft.client.sounds.AudioStream;
import static com.dfdyz.dpiano.client.audio.PianoSynth.*;

public final class PianoStream implements AudioStream {
    // Minecraft allocates at most eight streaming channels. Limit concurrent builds too.
    public static final int MAX_ENGINES = 8;
    private static final Semaphore ENGINES = new Semaphore(MAX_ENGINES);
    // Two 4 ms renders per OpenAL buffer. Four buffers on each side of the queue.
    private static final int FRAMES = RATE / 250;
    private static final float OUTPUT_GAIN = 2.81838f; // +9 dB before soft limiting
    private static final long RENDER_NS = FRAMES * 1_000_000_000L / RATE;
    private record Event(long time, long sequence, int status, int key, int value, int noteId) implements Comparable<Event> {
        @Override public int compareTo(Event other) {
            int order = Long.compare(time, other.time);
            return order != 0 ? order : Long.compare(sequence, other.sequence);
        }
    }
    private long sequence;
    private volatile long smoothedLatency;

    public long queueLatency() { return smoothedLatency; }
    private final SurgeSession surge;
    public volatile long lastAudible;
    // Each switch gets its own queue so an outgoing engine cannot consume new notes.
    private record Input(Tone tone, PriorityBlockingQueue<Event> events) {
        Input(Tone tone) { this(tone, new PriorityBlockingQueue<>(1024)); }
    }
    private volatile Input input;
    private volatile Input loaded;
    private final float[] strings = new float[DussekSynth.KEY_COUNT * DussekSynth.KEY_STRIDE];
    private volatile boolean snapshotRequested;
    private Input snapshotSource;
    private final AudioFormat format;
    private final ByteBuffer[] ring = new ByteBuffer[4];
    private final ByteBuffer output;
    private final Thread worker;
    private volatile long written, read;
    public volatile boolean closed;
    public volatile boolean ready;
    public volatile boolean lidOpen;
    public volatile PianoSettings settings;
    public volatile PianoSettings.Tuning loadedTuning;
    public volatile float[] originalFelt;
    public volatile boolean loadedLidOpen;
    public volatile String failure;
    private final boolean[] audible = new boolean[ring.length];
    public volatile long audibleReads;
    public volatile int underruns;
    private final long[] chunkTimes = new long[ring.length];
    private volatile long outputLatency;
    private final java.util.BitSet[] attacks = new java.util.BitSet[ring.length];
    private final java.util.concurrent.atomic.AtomicLongArray outputAttacks = new java.util.concurrent.atomic.AtomicLongArray(128);

    public long outputAttackNanos(int key) { return outputAttacks.get(key); }
    private long nextTime;

    public long outputLatencyNanos() {
        return outputLatency;
    }

    public PianoStream(Tone tone, boolean lidOpen, PianoSettings settings) {
        this(tone, lidOpen, settings, null);
    }

    public PianoStream(Tone tone, boolean lidOpen, PianoSettings settings, SurgeSession surge) {
        this.surge = surge;
        this.settings = settings;
        this.lidOpen = lidOpen;
        input = new Input(tone);
        format = new AudioFormat(RATE, 16, surge == null ? 1 : 2, true, false);
        int bytes = FRAMES * 2 * format.getFrameSize();
        output = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
        for (int i = 0; i < ring.length; i++) {
            attacks[i] = new java.util.BitSet(128);
            ring[i] = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
        }
        worker = Thread.ofPlatform().daemon().name(surge == null ? "Dussek synthesis" : "Surge synthesis").start(this::run);
    }

    public boolean select(Tone tone) {
        if (input.tone == tone) return false;
        input = new Input(tone);
        LockSupport.unpark(worker);
        return true;
    }

    public Tone loadedTone() {
        Input current = loaded;
        return current != null && current == input ? current.tone : null;
    }

    // The UI owns the array until it requests another snapshot. Never wait on the audio thread.
    public float[] stringFrame() {
        return !snapshotRequested && snapshotSource == input ? strings : null;
    }

    public void requestStrings() {
        snapshotRequested = true;
    }

    public void enqueue(long time, int status, int key, int value) {
        enqueue(time, status, key, value, -1);
    }

    public synchronized void enqueue(long time, int status, int key, int value, int noteId) {
        if (closed) return;
        var events = input.events;
        if (events.size() >= 1024) {
            events.clear();
            if (surge != null) surge.clearKeys();
            long now = System.nanoTime();
            for (int channel = 0; channel < (surge == null ? 1 : 16); channel++) {
                events.add(new Event(now, sequence++, 0xb0 | channel, 64, 0, -1));
            }
            events.add(new Event(now, sequence++, 0xb0, 123, 0, -1));
        }
        events.add(new Event(time, sequence++, status, key, value, noteId));
    }

    private void run() {
        try {
            if (ENGINES.tryAcquire(500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                try {
                    while (!closed) synthesize(input);
                } finally {
                    closed = true;
                    ENGINES.release();
                }
                return;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        if (!closed) {
            failure = "Piano channel limit";
            closed = true;
        }
    }

    public boolean terminated() { return !worker.isAlive(); }

    private void synthesize(Input current) {
        boolean initialLid = lidOpen;
        try (PianoSynth synth = surge == null ? new DussekSynth(current.tone, initialLid, settings) : surge.open()) {
            if (synth instanceof DussekSynth piano) {
                loadedLidOpen = initialLid;
                originalFelt = piano.originalFelt();
            }
            loaded = current;
            nextTime = 0;
            while (!closed && current == input) {
                // Channel.updateStream may consume all four buffers in a single call.
                if (written - read >= ring.length) {
                    LockSupport.park();
                    continue;
                }
                if (synth instanceof DussekSynth piano) {
                    loadedLidOpen = piano.update(lidOpen, settings);
                    loadedTuning = piano.tuning();
                } else {
                    surge.update();
                }
                int slot = (int) (written % ring.length);
                ByteBuffer chunk = ring[slot].clear();
                audible[slot] = false;
                attacks[slot].clear();
                // Map the preceding input window onto this chunk, preserving sub-block timing.
                long now = System.nanoTime();
                if (nextTime == 0 || now - nextTime > 50_000_000L && current.events.isEmpty()) {
                    Event first = current.events.peek();
                    nextTime = first == null ? now : Math.min(now, first.time);
                } else if (ready && nextTime > now) {
                    nextTime = now - 2 * RENDER_NS;
                }
                chunkTimes[slot] = nextTime;
                for (int block = 0; block < 2; block++) {
                    audible[slot] |= render(synth, chunk, current.events);
                    nextTime += RENDER_NS;
                }
                if (audible[slot]) lastAudible = System.nanoTime();
                chunk.flip();
                written++;
                if (snapshotRequested && synth instanceof DussekSynth piano) {
                    piano.readStrings(strings);
                    snapshotSource = current;
                    snapshotRequested = false;
                }
                if (written == ring.length) ready = true;
            }
        } catch (Exception | LinkageError e) {
            DussekPiano.LOGGER.error("Synthesis failed for {}", surge == null ? current.tone : "Surge XT", e);
            failure = e.getMessage() == null ? e.toString() : e.getMessage();
            closed = true;
        }
    }

    private boolean render(PianoSynth synth, ByteBuffer chunk, PriorityBlockingQueue<Event> events) {
        int offset = 0;
        int capacity = surge == null ? MAX_EVENTS : surge.eventCapacity();
        for (int n = 0; n < capacity; n++) {
            Event event = events.peek();
            if (event == null) break;
            long frame = (event.time - nextTime) * RATE / 1_000_000_000L;
            if (frame >= FRAMES) break;
            if (!events.remove(event)) continue;
            offset = (int) Math.max(offset, frame);
            if ((event.status & 0xf0) == 0x90 && event.value > 0) attacks[(int) (written % ring.length)].set(event.key);
            if (synth instanceof SurgeSession xt) {
                xt.midi(offset, event.status, event.key, event.value, event.noteId);
            } else {
                synth.midi(offset, event.status, event.key, event.value);
            }
        }
        ByteBuffer pcm = synth.render(FRAMES);
        float gain = surge == null ? OUTPUT_GAIN : surge.gain();
        float peak = 0;
        while (pcm.hasRemaining()) {
            float l = pcm.getFloat();
            float r = pcm.getFloat();
            peak = Math.max(peak, Math.max(Math.abs(l), Math.abs(r)));
            if (surge == null) chunk.putShort(sample((l + r) * 0.5f * gain));
            else chunk.putShort(sample(l * gain)).putShort(sample(r * gain));
        }
        return peak > 0.0001f;
    }

    private static short sample(float v) {
        if (!Float.isFinite(v)) return 0;
        float excess = Math.abs(v) - 0.8f;
        if (excess > 0) {
            v = Math.copySign(0.8f + excess / (1f + 5.5f * excess), v);
        }
        return (short) Math.clamp(Math.round(v * 32768f), -32768, 32767);
    }

    // Switch OpenAL layouts without replacing the synth or losing held notes.
    private volatile AudioStream sink;

    public AudioStream attach(boolean stereo) {
        if (surge == null) return this;
        sink = new AudioStream() {
            private final AudioFormat mono = new AudioFormat(RATE, 16, 1, true, false);
            @Override public AudioFormat getFormat() { return stereo ? format : mono; }
            @Override public ByteBuffer read(int bytes) {
                if (sink != this) return ByteBuffer.allocate(0);
                ByteBuffer samples = PianoStream.this.read(stereo ? bytes : bytes * 2);
                if (stereo) return samples;
                int write = 0;
                while (samples.hasRemaining()) {
                    samples.putShort(write, (short) ((samples.getShort() + samples.getShort()) / 2));
                    write += 2;
                }
                return samples.position(0).limit(write);
            }
            @Override public void close() {
                if (sink == this) PianoStream.this.close();
            }
        };
        return sink;
    }

    @Override public AudioFormat getFormat() { return format; }

    // OpenAL copies this buffer synchronously before calling read again.
    @Override public ByteBuffer read(int maxBytes) {
        output.clear();
        output.limit(Math.min(maxBytes, output.capacity()) / format.getFrameSize() * format.getFrameSize());
        if (read < written) {
            int slot = (int) (read % ring.length);
            ByteBuffer chunk = ring[slot];
            // A replacement buffer goes behind the other three OpenAL buffers.
            if (chunk.position() == 0) {
                outputLatency = System.nanoTime() - chunkTimes[slot] + 3 * 2 * RENDER_NS;
                if (outputLatency > 0 && outputLatency < 200_000_000L) {
                    smoothedLatency = smoothedLatency == 0 ? outputLatency : (7 * smoothedLatency + outputLatency) / 8;
                }
            }
            int bytes = Math.min(chunk.remaining(), output.remaining());
            output.put(0, chunk, chunk.position(), bytes).position(bytes);
            chunk.position(chunk.position() + bytes);
            if (!chunk.hasRemaining()) {
                var keys = attacks[slot];
                for (int key = keys.nextSetBit(0); key >= 0; key = keys.nextSetBit(key + 1)) {
                    outputAttacks.set(key, System.nanoTime() + 3 * 2 * RENDER_NS);
                }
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
