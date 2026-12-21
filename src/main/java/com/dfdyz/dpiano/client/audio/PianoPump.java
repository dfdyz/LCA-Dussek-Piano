package com.dfdyz.dpiano.client.audio;

import com.mojang.blaze3d.audio.Channel;
import java.util.ArrayList;
import net.neoforged.neoforge.client.event.sound.PlayStreamingSourceEvent;

public final class PianoPump {
    private record Entry(PianoSound.Output sound, Channel channel) {}
    // SoundEngineExecutor.flush replaces the thread, so stale channels can't cross a reload.
    private static final ThreadLocal<ArrayList<Entry>> CHANNELS = ThreadLocal.withInitial(ArrayList::new);

    public static void onPlay(PlayStreamingSourceEvent event) {
        if (event.getSound() instanceof PianoSound.Output sound) {
            CHANNELS.get().add(new Entry(sound, event.getChannel()));
        }
    }

    public static boolean pump() {
        var entries = CHANNELS.get();
        for (int i = entries.size() - 1; i >= 0; i--) {
            Entry entry = entries.get(i);
            if (entry.sound.isStopped()) entries.remove(i);
            else entry.channel.updateStream();
        }
        return !entries.isEmpty();
    }
}
