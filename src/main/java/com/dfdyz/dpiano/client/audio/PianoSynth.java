package com.dfdyz.dpiano.client.audio;

import java.nio.ByteBuffer;

/** Single-threaded pull API. Offsets are relative to the next render call. */
public interface PianoSynth extends AutoCloseable {
    int RATE = 48000;
    int BLOCK = 256;
    int MAX_EVENTS = 256;

    void midi(int frame, int status, int data1, int data2);

    /** Returns interleaved L/R float32 samples, valid until the next render. */
    ByteBuffer render(int frames);

    @Override void close();
}
