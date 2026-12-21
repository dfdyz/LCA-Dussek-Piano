package com.dfdyz.dpiano.common.storage;

import com.dfdyz.dpiano.common.component.PianoProfile;
import com.dfdyz.dpiano.common.component.SurgeProfile;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import java.io.IOException;
import java.nio.file.*;
import java.util.UUID;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/** A versioned profile with an explicit type. No client file names enter server paths. */
public final class ProfileFiles {
    private static final int MAGIC = 0x4c434101;
    public static final int LIMIT = 56 * 1024;

    private ProfileFiles() {}

    public static Path root(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve("lca_daw");
    }

    public static Path path(Path root, UUID id, boolean surge) {
        return root.resolve(surge ? "surge_cfg" : "dussek_cfg").resolve(id.toString());
    }

    public static byte[] encode(Object profile) {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            buf.writeInt(MAGIC);
            buf.writeBoolean(profile instanceof SurgeProfile);
            if (profile instanceof SurgeProfile surge) SurgeProfile.STREAM.encode(buf, surge);
            else PianoProfile.STREAM.encode(buf, (PianoProfile) profile);
            if (buf.readableBytes() > LIMIT) throw new IllegalArgumentException("Oversized profile");
            return ByteBufUtil.getBytes(buf);
        } finally {
            buf.release();
        }
    }

    public static Object decode(byte[] bytes, boolean surge) throws IOException {
        if (bytes.length > LIMIT) throw new IOException("Oversized profile");
        var buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(bytes));
        try {
            if (buf.readInt() != MAGIC || buf.readBoolean() != surge) throw new IOException("Wrong profile type or version");
            Object result = surge ? SurgeProfile.STREAM.decode(buf) : PianoProfile.STREAM.decode(buf);
            if (buf.isReadable()) throw new IOException("Trailing profile data");
            return result;
        } catch (RuntimeException invalid) {
            throw new IOException("Invalid instrument profile", invalid);
        } finally {
            buf.release();
        }
    }

    public static Object read(Path file, boolean surge) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing profile " + file);
        try (var input = Files.newInputStream(file)) {
            return decode(input.readNBytes(LIMIT + 1), surge);
        }
    }

    public static void write(Path file, byte[] bytes) throws IOException {
        Files.createDirectories(file.getParent());
        var temp = Files.createTempFile(file.getParent(), "profile", ".tmp");
        try {
            Files.write(temp, bytes);
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
