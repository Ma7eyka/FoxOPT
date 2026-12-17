package com.vulkanneoforge.shader;

import com.mojang.renderpearl.api.pipeline.ShaderSource;
import com.vulkanneoforge.VnfSettings;
import com.vulkanneoforge.VulkanNeoForge;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;
import org.lwjgl.util.shaderc.ShadercIncludeResult;

/**
 * On-disk cache of compiled SPIR-V.
 *
 * <p>The key hashes everything that goes into a compile except include contents: shader name,
 * source, stage, defines, the compiler's macro switches and our compile settings. Includes are
 * only known once shaderc resolves them, so each entry records the includes it used with a hash
 * of their content; a lookup re-resolves those includes through the same {@link ShaderSource}
 * and rejects the entry if any changed (resource packs can override includes).
 */
public final class SpirvCache {
    private static final int MAGIC = 0x564E4653; // "VNFS"
    private static final int FORMAT_VERSION = 1;

    /** Includes resolved during the compile running on this thread: request string -> content hash. */
    private static final ThreadLocal<@Nullable Map<String, byte[]>> RECORDING = new ThreadLocal<>();

    private SpirvCache() {
    }

    public static Path dir() {
        return VnfSettings.cacheDir().resolve("spirv");
    }

    public static String key(String name, String source, String stage, Map<String, String> defines, List<String> flags, String compilerSwitches) {
        MessageDigest digest = sha256();
        update(digest, "v" + FORMAT_VERSION);
        update(digest, org.lwjgl.Version.getVersion()); // pins the bundled shaderc build
        update(digest, compilerSwitches);
        update(digest, "opt=" + VnfSettings.SPIRV_OPTIMIZE + ",strip=" + VnfSettings.SPIRV_STRIP_DEBUG);
        update(digest, name);
        update(digest, stage);
        defines.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> update(digest, e.getKey() + "=" + e.getValue()));
        flags.stream().sorted().forEach(f -> update(digest, "flag:" + f));
        update(digest, source);
        return HexFormat.of().formatHex(digest.digest());
    }

    public static void beginRecording() {
        RECORDING.set(new LinkedHashMap<>());
    }

    public static Map<String, byte[]> endRecording() {
        Map<String, byte[]> recorded = RECORDING.get();
        RECORDING.remove();
        return recorded == null ? Map.of() : recorded;
    }

    /** Called from the include callback with what shaderc is about to receive. */
    public static void recordInclude(String requested, ShaderSource.@Nullable CachedIncludeSource result) {
        Map<String, byte[]> recorded = RECORDING.get();
        if (recorded != null) {
            recorded.putIfAbsent(requested, hashInclude(result));
        }
    }

    public static @Nullable ByteBuffer load(String key, ShaderSource shaderSource) {
        Path file = dir().resolve(key + ".bin");
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException e) {
            VulkanNeoForge.LOGGER.warn("Could not read SPIR-V cache entry {}", file, e);
            return null;
        }
        try (DataInputStream in = new DataInputStream(new java.io.ByteArrayInputStream(bytes))) {
            if (in.readInt() != MAGIC || in.readInt() != FORMAT_VERSION) {
                return null;
            }
            int includes = in.readInt();
            for (int i = 0; i < includes; i++) {
                String requested = in.readUTF();
                byte[] expected = in.readNBytes(32);
                Identifier id = Identifier.tryParse(requested);
                ShaderSource.CachedIncludeSource current = id == null ? null : shaderSource.getInclude(id);
                if (!Arrays.equals(expected, hashInclude(current))) {
                    return null; // an include changed (e.g. resource pack): recompile
                }
            }
            int length = in.readInt();
            byte[] spv = in.readNBytes(length);
            if (spv.length != length || length % 4 != 0) {
                return null;
            }
            return ByteBuffer.wrap(spv);
        } catch (IOException e) {
            return null;
        }
    }

    public static void store(String key, Map<String, byte[]> includes, ByteBuffer spv) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(spv.remaining() + 256);
            try (DataOutputStream out = new DataOutputStream(bytes)) {
                out.writeInt(MAGIC);
                out.writeInt(FORMAT_VERSION);
                out.writeInt(includes.size());
                for (Map.Entry<String, byte[]> e : includes.entrySet()) {
                    out.writeUTF(e.getKey());
                    out.write(e.getValue());
                }
                byte[] data = new byte[spv.remaining()];
                spv.duplicate().get(data);
                out.writeInt(data.length);
                out.write(data);
            }
            Path dir = dir();
            Files.createDirectories(dir);
            Path tmp = dir.resolve(key + "." + ThreadLocalRandom.current().nextInt(Integer.MAX_VALUE) + ".tmp");
            Files.write(tmp, bytes.toByteArray());
            Files.move(tmp, dir.resolve(key + ".bin"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            VulkanNeoForge.LOGGER.warn("Could not write SPIR-V cache entry {}", key, e);
        }
    }

    private static byte[] hashInclude(ShaderSource.@Nullable CachedIncludeSource include) {
        MessageDigest digest = sha256();
        if (include == null) {
            update(digest, "<missing>");
        } else {
            // Vanilla writes both strings without a NUL terminator (memUTF8(s, false)) and sets the
            // *_length fields. LWJGL's source_name()/content() getters ignore those lengths and
            // strlen (memByteBufferNT1), reading past the allocation, so build the views by hand.
            long ptr = include.includeResultPtr();
            ByteBuffer name = org.lwjgl.system.MemoryUtil.memByteBuffer(
                org.lwjgl.system.MemoryUtil.memGetAddress(ptr + ShadercIncludeResult.SOURCE_NAME),
                (int) org.lwjgl.system.MemoryUtil.memGetAddress(ptr + ShadercIncludeResult.SOURCE_NAME_LENGTH));
            ByteBuffer content = org.lwjgl.system.MemoryUtil.memByteBuffer(
                org.lwjgl.system.MemoryUtil.memGetAddress(ptr + ShadercIncludeResult.CONTENT),
                (int) org.lwjgl.system.MemoryUtil.memGetAddress(ptr + ShadercIncludeResult.CONTENT_LENGTH));
            digest.update(ByteBuffer.allocate(4).putInt(name.remaining()).flip());
            digest.update(name);
            digest.update(content);
        }
        return digest.digest();
    }

    private static void update(MessageDigest digest, String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(4).putInt(bytes.length).flip());
        digest.update(bytes);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

}
