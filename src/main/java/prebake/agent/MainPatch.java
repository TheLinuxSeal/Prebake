package prebake.agent;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Inserts {@code owner.name(args)} at the start of a class's {@code public static void main(String[])}.
 *
 * <p>The agent patches Fabric's Knot main classes with it before any game class loads. It edits the class file
 * directly instead of using ASM, because prebake.jar sits on the game's class path as an agent and must not bring a
 * second copy of the ASM that Fabric Loader ships.
 *
 * <p>The inserted code is {@code aload_0; invokestatic}: 4 bytes, which keeps the 4-byte alignment that
 * {@code tableswitch} and {@code lookupswitch} padding depends on. Branch offsets are relative and stay valid; the
 * absolute offsets in the exception table, the stack map and the debug tables move by 4.
 */
final class MainPatch {
    private static final int INSERTED = 4;
    private static final String MAIN_DESCRIPTOR = "([Ljava/lang/String;)V";
    private static final int ACC_STATIC = 0x0008;

    private MainPatch() {
    }

    /**
     * The patched class, or null if it has no static {@code main(String[])} or contains something this patcher does
     * not handle (the caller then leaves the class alone).
     */
    static byte[] insertCall(byte[] classFile, String owner, String name) {
        try {
            return patch(classFile, owner, name);
        } catch (BufferUnderflowException | IllegalArgumentException | IndexOutOfBoundsException e) {
            return null;
        }
    }

    private static byte[] patch(byte[] classFile, String owner, String name) {
        ByteBuffer in = ByteBuffer.wrap(classFile);
        if (in.getInt() != 0xCAFEBABE) return null;
        in.getShort(); // minor
        in.getShort(); // major

        int cpCountPos = in.position();
        int cpCount = u2(in);
        String[] utf8 = new String[cpCount];

        for (int i = 1; i < cpCount; i++) {
            int tag = in.get() & 0xFF;

            switch (tag) {
                case 1 -> {
                    byte[] bytes = new byte[u2(in)];
                    in.get(bytes);
                    // Only compared with ASCII names, whose modified UTF-8 form is plain ASCII.
                    utf8[i] = new String(bytes, StandardCharsets.ISO_8859_1);
                }
                case 3, 4 -> skip(in, 4);
                case 5, 6 -> {
                    skip(in, 8);
                    i++; // takes two entries
                }
                case 7, 8, 16, 19, 20 -> skip(in, 2);
                case 9, 10, 11, 12, 17, 18 -> skip(in, 4);
                case 15 -> skip(in, 3);
                default -> {
                    return null;
                }
            }
        }

        int cpEnd = in.position();
        if (cpCount + 6 > 0xFFFF) return null;

        skip(in, 6); // access, this, super
        skip(in, 2 * u2(in)); // interfaces

        int fields = u2(in);
        for (int i = 0; i < fields; i++) skipMember(in);

        int codeStart = -1;
        int codeLength = 0;
        int methods = u2(in);

        for (int i = 0; i < methods; i++) {
            int access = u2(in);
            String methodName = utf8[u2(in)];
            String descriptor = utf8[u2(in)];
            boolean target = (access & ACC_STATIC) != 0 && "main".equals(methodName) && MAIN_DESCRIPTOR.equals(descriptor);
            int attributes = u2(in);

            for (int a = 0; a < attributes; a++) {
                int start = in.position();
                String attributeName = utf8[u2(in)];
                int length = in.getInt();

                if (target && "Code".equals(attributeName)) {
                    codeStart = start;
                    codeLength = 6 + length;
                }

                skip(in, length);
            }
        }

        if (codeStart < 0) return null;

        // New constant pool entries: the hook's class and method reference.
        int first = cpCount;
        int methodRef = first + 5;
        ByteArrayOutputStream entries = new ByteArrayOutputStream();
        DataOutputStream cp = new DataOutputStream(entries);

        try {
            utf8Entry(cp, owner);                 // first
            cp.writeByte(7);                      // first + 1: Class
            cp.writeShort(first);
            utf8Entry(cp, name);                  // first + 2
            utf8Entry(cp, MAIN_DESCRIPTOR);       // first + 3
            cp.writeByte(12);                     // first + 4: NameAndType
            cp.writeShort(first + 2);
            cp.writeShort(first + 3);
            cp.writeByte(10);                     // first + 5: Methodref
            cp.writeShort(first + 1);
            cp.writeShort(first + 4);
        } catch (IOException e) {
            throw new IllegalStateException(e); // in-memory
        }

        byte[] code = patchCode(ByteBuffer.wrap(classFile, codeStart, codeLength).slice(), utf8, methodRef);
        if (code == null) return null;

        ByteArrayOutputStream out = new ByteArrayOutputStream(classFile.length + entries.size() + 32);
        out.write(classFile, 0, cpCountPos);
        out.write((cpCount + 6) >>> 8);
        out.write(cpCount + 6);
        out.write(classFile, cpCountPos + 2, cpEnd - cpCountPos - 2);
        out.writeBytes(entries.toByteArray());
        out.write(classFile, cpEnd, codeStart - cpEnd);
        out.writeBytes(code);
        out.write(classFile, codeStart + codeLength, classFile.length - codeStart - codeLength);
        return out.toByteArray();
    }

    /** The rewritten Code attribute, header included, or null if it has a sub-attribute this patcher does not know. */
    private static byte[] patchCode(ByteBuffer in, String[] utf8, int methodRef) {
        int nameIndex = u2(in);
        in.getInt(); // length, recomputed
        int maxStack = u2(in);
        int maxLocals = u2(in);
        int codeLength = in.getInt();
        if (codeLength + INSERTED > 0xFFFF) return null;

        byte[] code = new byte[codeLength];
        in.get(code);

        ByteArrayOutputStream body = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(body);

        try {
            out.writeShort(Math.max(maxStack, 1));
            out.writeShort(maxLocals);
            out.writeInt(codeLength + INSERTED);
            out.writeByte(0x2A); // aload_0
            out.writeByte(0xB8); // invokestatic
            out.writeShort(methodRef);
            out.write(code);

            int handlers = u2(in);
            out.writeShort(handlers);

            for (int i = 0; i < handlers; i++) {
                out.writeShort(u2(in) + INSERTED); // start_pc
                out.writeShort(u2(in) + INSERTED); // end_pc
                out.writeShort(u2(in) + INSERTED); // handler_pc
                out.writeShort(u2(in));            // catch_type
            }

            int attributes = u2(in);
            out.writeShort(attributes);

            for (int a = 0; a < attributes; a++) {
                int attributeNameIndex = u2(in);
                int length = in.getInt();
                ByteBuffer attribute = in.slice(in.position(), length);
                skip(in, length);

                byte[] patched = switch (utf8[attributeNameIndex]) {
                    case "StackMapTable" -> stackMapTable(attribute);
                    case "LineNumberTable" -> lineNumberTable(attribute);
                    case "LocalVariableTable", "LocalVariableTypeTable" -> localVariableTable(attribute);
                    case null, default -> null;
                };

                if (patched == null) return null;
                out.writeShort(attributeNameIndex);
                out.writeInt(patched.length);
                out.write(patched);
            }
        } catch (IOException e) {
            throw new IllegalStateException(e); // in-memory
        }

        ByteArrayOutputStream result = new ByteArrayOutputStream(body.size() + 6);
        result.write(nameIndex >>> 8);
        result.write(nameIndex);
        int length = body.size();
        result.write(length >>> 24);
        result.write(length >>> 16);
        result.write(length >>> 8);
        result.write(length);
        result.writeBytes(body.toByteArray());
        return result.toByteArray();
    }

    /** Frame offsets are deltas from the previous frame, so only the first frame's offset changes. */
    private static byte[] stackMapTable(ByteBuffer in) {
        int frames = u2(in);
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.remaining() + 4);
        out.write(frames >>> 8);
        out.write(frames);

        if (frames > 0) {
            int type = in.get() & 0xFF;

            if (type <= 63) { // same_frame
                writeFrameHeader(out, type + INSERTED, 0, 251);
            } else if (type <= 127) { // same_locals_1_stack_item_frame
                writeFrameHeader(out, type - 64 + INSERTED, 64, 247);
            } else if (type >= 247) { // extended forms: explicit u2 offset_delta
                out.write(type);
                int delta = u2(in) + INSERTED;
                out.write(delta >>> 8);
                out.write(delta);
            } else {
                return null; // reserved frame types
            }
        }

        byte[] rest = new byte[in.remaining()];
        in.get(rest);
        out.writeBytes(rest);
        return out.toByteArray();
    }

    /** A compact frame type if the new delta still fits in it, else its extended form. */
    private static void writeFrameHeader(ByteArrayOutputStream out, int delta, int compactBase, int extendedType) {
        if (delta <= 63) {
            out.write(compactBase + delta);
        } else {
            out.write(extendedType);
            out.write(delta >>> 8);
            out.write(delta);
        }
    }

    private static byte[] lineNumberTable(ByteBuffer in) {
        ByteBuffer out = ByteBuffer.allocate(in.remaining());
        int count = u2(in);
        out.putShort((short) count);

        for (int i = 0; i < count; i++) {
            out.putShort((short) (u2(in) + INSERTED)); // start_pc
            out.putShort(in.getShort());               // line_number
        }

        return out.array();
    }

    /** A variable whose scope starts at 0 (the parameters) keeps its start and covers the inserted code too. */
    private static byte[] localVariableTable(ByteBuffer in) {
        ByteBuffer out = ByteBuffer.allocate(in.remaining());
        int count = u2(in);
        out.putShort((short) count);

        for (int i = 0; i < count; i++) {
            int start = u2(in);
            int length = u2(in);

            if (start == 0) {
                out.putShort((short) 0);
                out.putShort((short) (length + INSERTED));
            } else {
                out.putShort((short) (start + INSERTED));
                out.putShort((short) length);
            }

            out.putShort(in.getShort()); // name
            out.putShort(in.getShort()); // descriptor or signature
            out.putShort(in.getShort()); // index
        }

        return out.array();
    }

    private static void utf8Entry(DataOutputStream out, String value) throws IOException {
        out.writeByte(1);
        out.writeUTF(value); // modified UTF-8 with a u2 length, as class files store it
    }

    private static void skipMember(ByteBuffer in) {
        skip(in, 6); // access, name, descriptor
        int attributes = u2(in);

        for (int i = 0; i < attributes; i++) {
            skip(in, 2);
            skip(in, in.getInt());
        }
    }

    private static int u2(ByteBuffer in) {
        return in.getShort() & 0xFFFF;
    }

    private static void skip(ByteBuffer in, int bytes) {
        if (bytes < 0) throw new IllegalArgumentException("negative length");
        in.position(in.position() + bytes);
    }
}
