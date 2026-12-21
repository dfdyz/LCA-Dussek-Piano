package com.dfdyz.dpiano.common.component;

import com.dfdyz.dpiano.common.network.EditSurge;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.neoforged.neoforge.attachment.AttachmentSyncHandler;
import net.neoforged.neoforge.attachment.IAttachmentHolder;
import net.neoforged.neoforge.network.PacketDistributor;
import org.ywzj.midi.entity.InstrumentEntity;

/** The common side only processes factory IDs and ordered edits, never native engine data. */
public record SurgeProfile(long revision, UUID token, long resetVersion, String patchId, String contentHash,
                           float volume, int polyphony, List<SurgeEdit> edits, int sharedPrefix) {
    private static final int FORMAT = 1;
    private static final int MAX_EDITS = 2048;
    private static final int MAX_BYTES = 48 * 1024;
    private static final String INITIAL = "Basses/Bass 4.fxp";
    private static final Map<String, String> FACTORY = factory();
    private static final List<String> FACTORY_IDS = FACTORY.keySet().stream().sorted().toList();
    public static final SurgeProfile DEFAULT = new SurgeProfile(0, new UUID(0, 0), 0, INITIAL,
            hashOf(INITIAL), 1, 16, List.of(), 0);

    private static final Set<String> WAVETABLES = wavetables();

    public static boolean hasWavetable(String name) { return WAVETABLES.contains(name); }

    private static Set<String> wavetables() {
        var in = SurgeProfile.class.getResourceAsStream("/dussek_piano/surge/wavetables.txt");
        if (in == null) throw new IllegalStateException("Missing Surge wavetable index");
        try (var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            return Set.copyOf(reader.lines().toList());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Map<String, String> factory() {
        var in = SurgeProfile.class.getResourceAsStream("/dussek_piano/surge/factory.tsv");
        if (in == null) throw new IllegalStateException("Missing Surge factory index");
        Map<String, String> patches = new HashMap<>();
        try (var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null;) {
                String[] fields = line.split("\t", 2);
                if (fields.length != 2 || !fields[0].matches("[a-f0-9]{64}") || patches.put(fields[1], fields[0]) != null) {
                    throw new IOException("Invalid Surge factory index entry");
                }
            }
            return Map.copyOf(patches);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static List<String> factoryIds() { return FACTORY_IDS; }

    public static String hashOf(String patchId) {
        String hash = FACTORY.get(patchId);
        if (hash == null) throw new IllegalArgumentException("Unknown Surge factory patch");
        return hash;
    }

    public SurgeProfile {
        edits = List.copyOf(edits);
        if (!hashOf(patchId).equals(contentHash) || revision < 0 || resetVersion < 0 || resetVersion > revision
                || !Float.isFinite(volume) || volume < 0 || volume > 1 || polyphony < 2 || polyphony > 64
                || edits.size() > MAX_EDITS || sharedPrefix < 0 || sharedPrefix > edits.size()) {
            throw new IllegalArgumentException("Invalid Surge profile");
        }
        int bytes = 1024;
        for (SurgeEdit edit : edits) bytes += edit.maxEncodedBytes();
        if (bytes > MAX_BYTES) throw new IllegalArgumentException("Surge profile too large");
        if (waveHashes(edits).size() > 8) throw new IllegalArgumentException("Too many custom wavetables");
    }

    private static Set<String> waveHashes(List<SurgeEdit> edits) {
        Set<String> hashes = new HashSet<>();
        for (SurgeEdit edit : edits) if (edit.kind() == SurgeEdit.Kind.PCM_WAVETABLE) hashes.add(edit.text());
        return hashes;
    }

    public Set<String> waveHashes() { return waveHashes(edits); }

    public double tempo() {
        for (var edit : edits.reversed()) if (edit.kind() == SurgeEdit.Kind.TEMPO) return edit.value();
        return 120;
    }

    public SurgeProfile replacing(SurgeProfile current) {
        long next = current.revision + 1;
        return new SurgeProfile(next, UUID.randomUUID(), next, patchId, contentHash, volume, polyphony, edits, 0);
    }

    public static void append(List<SurgeEdit> edits, SurgeEdit change) {
        if (!edits.isEmpty() && change.replaces(edits.getLast())) edits.removeLast();
        edits.add(change);
    }

    public SurgeProfile update(UUID next, String patch, float gain, int voices, List<SurgeEdit> changes) {
        boolean reset = !patch.isEmpty();
        String id = reset ? patch : patchId;
        List<SurgeEdit> result = reset ? new ArrayList<>() : new ArrayList<>(edits);
        int prefix = result.size();
        for (SurgeEdit change : changes) {
            // Slot 9 uses Surge's Parameter::intUnscaledFromFloat for the polyphony limit.
            if (change.kind() == SurgeEdit.Kind.PARAMETER && change.index() == 9) {
                voices = 2 + (int) ((change.value() - 0.005) / 0.99 * 62 + 0.5);
            }
            append(result, change);
            prefix = Math.min(prefix, result.size() - 1);
        }
        return new SurgeProfile(revision + 1, next, reset ? revision + 1 : resetVersion,
                id, hashOf(id), gain, voices, result, prefix);
    }

    /** Null means the old engine must be reset, including a card applied to the same preset. */
    public List<SurgeEdit> changesSince(SurgeProfile old) {
        if (old == null || old.resetVersion != resetVersion || !patchId.equals(old.patchId)
                || old.edits.size() > edits.size()) return null;
        int prefix = old.edits.size();
        if (prefix > 0 && edits.get(prefix - 1).replaces(old.edits.getLast())
                && !edits.get(prefix - 1).equals(old.edits.getLast())) prefix--;
        if (!edits.subList(0, prefix).equals(old.edits.subList(0, prefix))) return null;
        return edits.subList(prefix, edits.size());
    }

    public static void writeEdits(FriendlyByteBuf buf, List<SurgeEdit> changes) {
        buf.writeVarInt(changes.size());
        for (var change : changes) change.write(buf);
    }

    public static List<SurgeEdit> readEdits(FriendlyByteBuf buf) {
        int size = buf.readVarInt();
        if (size < 0 || size > MAX_EDITS) throw new IllegalArgumentException("Invalid Surge edit count");
        List<SurgeEdit> changes = new ArrayList<>(size);
        int start = buf.readerIndex();
        for (int i = 0; i < size; i++) {
            changes.add(SurgeEdit.read(buf));
            if (buf.readerIndex() - start > MAX_BYTES) throw new IllegalArgumentException("Too many Surge edits");
        }
        return changes;
    }

    private void write(FriendlyByteBuf buf, boolean full) {
        buf.writeVarInt(FORMAT);
        buf.writeVarLong(revision);
        buf.writeUUID(token);
        buf.writeVarLong(resetVersion);
        buf.writeUtf(patchId, 256);
        buf.writeUtf(contentHash, 64);
        buf.writeFloat(volume);
        buf.writeVarInt(polyphony);
        buf.writeVarInt(sharedPrefix);
        buf.writeBoolean(full);
        int start = full ? 0 : sharedPrefix;
        writeEdits(buf, edits.subList(start, edits.size()));
    }

    private static SurgeProfile read(FriendlyByteBuf buf, SurgeProfile old, IAttachmentHolder holder) {
        if (buf.readVarInt() != FORMAT) throw new IllegalArgumentException("Unsupported Surge profile format");
        long revision = buf.readVarLong();
        UUID token = buf.readUUID();
        long reset = buf.readVarLong();
        String patch = buf.readUtf(256), hash = buf.readUtf(64);
        float volume = buf.readFloat();
        int polyphony = buf.readVarInt(), prefix = buf.readVarInt();
        boolean full = buf.readBoolean();
        List<SurgeEdit> edits = readEdits(buf);
        if (!full && prefix != 0) {
            if (old == null || old.revision + 1 != revision || old.resetVersion != reset || !old.patchId.equals(patch)
                    || prefix < 0 || prefix > old.edits.size()) {
                if (!(holder instanceof InstrumentEntity instrument)) throw new IllegalArgumentException("Invalid Surge delta");
                PacketDistributor.sendToServer(new EditSurge.Resync(instrument.getUUID()));
                return old;
            }
            edits.addAll(0, old.edits.subList(0, prefix));
        }
        return new SurgeProfile(revision, token, reset, patch, hash, volume, polyphony, edits, prefix);
    }

    public static final AttachmentSyncHandler<SurgeProfile> SYNC = new AttachmentSyncHandler<>() {
        @Override public void write(RegistryFriendlyByteBuf buf, SurgeProfile profile, boolean initialSync) {
            profile.write(buf, initialSync);
        }

        @Override public SurgeProfile read(IAttachmentHolder holder, RegistryFriendlyByteBuf buf, SurgeProfile previous) {
            return SurgeProfile.read(buf, previous, holder);
        }
    };

    public static final StreamCodec<ByteBuf, SurgeProfile> STREAM = StreamCodec.of(
            (buf, profile) -> profile.write(new FriendlyByteBuf(buf), true), buf -> read(new FriendlyByteBuf(buf), null, null));

    // One bounded binary representation for persistent attachments, card components and full sync.
    public static final Codec<SurgeProfile> CODEC = Codec.BYTE_BUFFER.comapFlatMap(bytes -> {
        if (bytes.remaining() > MAX_BYTES) return DataResult.error(() -> "Surge profile too large");
        var buf = Unpooled.wrappedBuffer(bytes);
        try {
            var profile = STREAM.decode(buf);
            if (buf.isReadable()) return DataResult.error(() -> "Unexpected trailing Surge data");
            return DataResult.success(profile);
        } catch (RuntimeException e) {
            return DataResult.error(() -> "Invalid Surge profile: " + e.getMessage());
        } finally {
            buf.release();
        }
    }, profile -> {
        var buf = Unpooled.buffer();
        try {
            STREAM.encode(buf, profile);
            return ByteBuffer.wrap(io.netty.buffer.ByteBufUtil.getBytes(buf));
        } finally {
            buf.release();
        }
    });
}
