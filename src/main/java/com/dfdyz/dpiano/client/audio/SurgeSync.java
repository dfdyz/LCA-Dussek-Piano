package com.dfdyz.dpiano.client.audio;

import com.dfdyz.dpiano.DussekPiano;
import com.dfdyz.dpiano.client.conductor.TrackSettings;
import com.dfdyz.dpiano.common.component.SurgeEdit;
import com.dfdyz.dpiano.common.component.SurgeProfile;
import com.dfdyz.dpiano.common.network.EditSurge;
import com.dfdyz.dpiano.common.network.SurgeWaveCache;
import com.dfdyz.dpiano.registries.ModAttachments;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.neoforged.neoforge.network.PacketDistributor;
import org.ywzj.midi.entity.InstrumentEntity;

/** All mutation runs on the client thread. The synth worker reads immutable predictions. */
public final class SurgeSync {
    private final InstrumentEntity source;
    private final ArrayDeque<SurgeProfile> pending = new ArrayDeque<>();
    private List<SurgeEdit> edits = new ArrayList<>();
    private SurgeProfile observed;
    private volatile SurgeProfile profile;
    private String patch = "";
    private long lastSend;
    private boolean waitingForWaves;

    public final TrackSettings track;

    public SurgeSync(TrackSettings track) {
        source = null;
        this.track = track;
        profile = observed = track.surge;
    }

    public SurgeSync(InstrumentEntity source) {
        track = null;
        this.source = source;
        profile = observed = source.getData(ModAttachments.SURGE_PROFILE);
        waitingForWaves = !SurgeWaveCache.request(source, observed);
    }

    public SurgeProfile profile() { return profile; }

    public void loadPatch(String id) {
        var next = base().update(UUID.randomUUID(), id, profile.volume(), profile.polyphony(), List.of());
        patch = id;
        edits.clear();
        profile = next;
        flush();
    }

    public void setParameter(int index, float value) {
        edit(SurgeEdit.parameter(index, value));
    }

    public void edit(SurgeEdit change) {
        List<SurgeEdit> batch = new ArrayList<>(edits);
        SurgeProfile.append(batch, change);
        if (batch.stream().mapToInt(SurgeEdit::maxEncodedBytes).sum() > EditSurge.MAX_BYTES) {
            flush();
            batch.clear();
            batch.add(change);
        }
        try {
            profile = base().update(UUID.randomUUID(), patch, profile.volume(), profile.polyphony(), batch);
        } catch (IllegalArgumentException limit) {
            DussekPiano.LOGGER.warn("Rejected Surge edit: {}", limit.getMessage());
            return;
        }
        edits = batch;
        if (edits.size() >= EditSurge.MAX_CHANGES || change.kind() == SurgeEdit.Kind.PCM_WAVETABLE) flush();
    }

    private SurgeProfile base() {
        return pending.isEmpty() ? observed : pending.getLast();
    }

    public void tick() {
        if (track != null) {
            flush();
            profile = observed = track.surge;
            return;
        }
        SurgeProfile current = source.getData(ModAttachments.SURGE_PROFILE);
        long now = System.nanoTime();
        if (waitingForWaves || current != observed) {
            waitingForWaves = !SurgeWaveCache.request(source, current);
            if (waitingForWaves) return;
        }
        if (current != observed) {
            observed = current;
            while (!pending.isEmpty() && pending.getFirst().revision() < current.revision()) pending.removeFirst();
            if (!pending.isEmpty() && pending.getFirst().token().equals(current.token())) {
                pending.removeFirst();
            } else {
                restore();
            }
        }
        if (pending.size() >= 100 || !pending.isEmpty() && now - lastSend > 5_000_000_000L) restore();
        if (now - lastSend >= 50_000_000L) flush();
    }

    private void restore() {
        pending.clear();
        edits.clear();
        patch = "";
        profile = observed;
    }

    public void flush() {
        if (patch.isEmpty() && edits.isEmpty()) return;
        if (track != null) {
            track.surge = observed = profile;
            track.raw = null;
            patch = "";
            edits.clear();
            track.changed();
            return;
        }
        if (source.isRemoved() || Minecraft.getInstance().getConnection() == null) {
            restore();
            return;
        }
        var previous = base();
        for (var edit : edits) {
            if (edit.kind() == SurgeEdit.Kind.PCM_WAVETABLE) SurgeWaveCache.upload(source, edit.text());
        }
        PacketDistributor.sendToServer(new EditSurge(source.getUUID(), previous.revision(), previous.token(),
                profile.token(), patch, profile.contentHash(), profile.volume(), profile.polyphony(), edits));
        pending.addLast(profile);
        patch = "";
        edits.clear();
        lastSend = System.nanoTime();
    }
}
