package com.dfdyz.dpiano.client;

import com.mojang.blaze3d.audio.Channel;
import net.neoforged.neoforge.client.event.sound.PlayStreamingSourceEvent;
import java.util.ArrayList;

public final class PianoPump {
    private record Entry(PianoStream stream, Channel channel) {}
    // SoundEngineExecutor.flush replaces the thread, so stale channels can't cross a reload.
    private static final ThreadLocal<ArrayList<Entry>> CHANNELS = ThreadLocal.withInitial(ArrayList::new);

    static void onPlay(PlayStreamingSourceEvent event) {
        if (event.getSound() instanceof PianoSound sound) {
            CHANNELS.get().add(new Entry(sound.stream, event.getChannel()));
        }
    }

    public static boolean pump() {
        var entries = CHANNELS.get();
        for (int i = entries.size() - 1; i >= 0; i--) {
            Entry entry = entries.get(i);
            if (entry.stream.closed) entries.remove(i);
            else entry.channel.updateStream();
        }
        return !entries.isEmpty();
    }
}
