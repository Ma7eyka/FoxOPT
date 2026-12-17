package com.vulkanneoforge.shader;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import org.jspecify.annotations.Nullable;

/**
 * Removes source-level debug data from SPIR-V (embedded GLSL source, file names, line tables,
 * "module processed" notes) while keeping OpName / OpMemberName. The frontend reflects vertex
 * inputs and uniforms by name, so names must survive; the rest is dead weight for the driver.
 */
public final class SpirvStripper {
    private static final int MAGIC = 0x07230203;
    private static final int OP_SOURCE_CONTINUED = 2;
    private static final int OP_SOURCE = 3;
    private static final int OP_SOURCE_EXTENSION = 4;
    private static final int OP_STRING = 7;
    private static final int OP_LINE = 8;
    private static final int OP_EXT_INST_IMPORT = 11;
    private static final int OP_NO_LINE = 317;
    private static final int OP_MODULE_PROCESSED = 330;

    private SpirvStripper() {
    }

    /**
     * @return stripped words as a new heap buffer, or {@code null} if the module should be left
     *     alone (not SPIR-V, malformed, or uses NonSemantic debug info that references OpStrings).
     */
    public static @Nullable ByteBuffer strip(ByteBuffer spv) {
        IntBuffer in = spv.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        int total = in.remaining();
        if (total < 5 || in.get(0) != MAGIC) {
            return null;
        }
        int[] out = new int[total];
        for (int i = 0; i < 5; i++) {
            out[i] = in.get(i);
        }
        int written = 5;
        int pos = 5;
        while (pos < total) {
            int first = in.get(pos);
            int count = first >>> 16;
            int opcode = first & 0xFFFF;
            if (count == 0 || pos + count > total) {
                return null;
            }
            if (opcode == OP_EXT_INST_IMPORT && literalStartsWith(in, pos + 2, count - 2, "NonSemantic.")) {
                return null;
            }
            boolean drop = opcode == OP_SOURCE || opcode == OP_SOURCE_CONTINUED || opcode == OP_SOURCE_EXTENSION
                || opcode == OP_STRING || opcode == OP_LINE || opcode == OP_NO_LINE || opcode == OP_MODULE_PROCESSED;
            if (!drop) {
                for (int i = 0; i < count; i++) {
                    out[written++] = in.get(pos + i);
                }
            }
            pos += count;
        }
        ByteBuffer result = ByteBuffer.allocate(written * 4).order(ByteOrder.LITTLE_ENDIAN);
        result.asIntBuffer().put(out, 0, written);
        return result;
    }

    private static boolean literalStartsWith(IntBuffer words, int start, int wordCount, String prefix) {
        StringBuilder sb = new StringBuilder();
        for (int w = 0; w < wordCount && sb.length() < prefix.length(); w++) {
            int word = words.get(start + w);
            for (int b = 0; b < 4; b++) {
                char c = (char) ((word >>> (8 * b)) & 0xFF);
                if (c == 0) {
                    return sb.toString().startsWith(prefix);
                }
                sb.append(c);
            }
        }
        return sb.toString().startsWith(prefix);
    }
}
