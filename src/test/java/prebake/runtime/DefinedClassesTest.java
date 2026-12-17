package prebake.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

class DefinedClassesTest {
    /** Has two-slot constants (long, double) and invokedynamic, which the constant pool reader must step over. */
    static final class Sample {
        static final long BIG = 1234567890123L;
        static final double HALF = 0.5;
        final Supplier<String> text = () -> "sample " + BIG + HALF;
    }

    private static byte[] bytesOf(Class<?> type) throws IOException {
        String file = type.getName().substring(type.getName().lastIndexOf('.') + 1) + ".class";
        try (InputStream in = type.getResourceAsStream(file)) {
            return in.readAllBytes();
        }
    }

    @Test
    void readsTheBinaryNameFromClassBytes() throws IOException {
        assertEquals("prebake.runtime.DefinedClassesTest$Sample", DefinedClasses.binaryName(bytesOf(Sample.class)));
        assertEquals("prebake.runtime.DefinedClasses", DefinedClasses.binaryName(bytesOf(DefinedClasses.class)));
        assertThrows(IOException.class, () -> DefinedClasses.binaryName(new byte[] {1, 2, 3, 4, 5, 6, 7, 8}));
    }

    @Test
    void indexLinesReadBack() throws IOException {
        byte[] bytes = bytesOf(Sample.class);
        String index = "# comment\n\n" + DefinedClasses.indexLine("a.B", bytes) + "\n";

        Map<String, String> entries = DefinedClasses.readIndex(new ByteArrayInputStream(index.getBytes(StandardCharsets.UTF_8)));

        assertEquals(Map.of("a.B", DefinedClasses.sha256(bytes)), entries);
        assertEquals(64, DefinedClasses.sha256(bytes).length());
    }

    @Test
    void refusesClassesThatTrainingDidNotSee() throws IOException {
        byte[] bytes = bytesOf(Sample.class);

        LinkageError error = assertThrows(LinkageError.class, () -> DefinedClasses.define(MethodHandles.lookup(), bytes));
        assertTrue(error.getMessage().contains("DefinedClassesTest$Sample"), error.getMessage());
        assertTrue(error.getMessage().contains("PREBAKE_TRACE=1"), error.getMessage());

        assertThrows(IllegalAccessException.class, () -> DefinedClasses.define(MethodHandles.publicLookup(), bytes));
    }
}
