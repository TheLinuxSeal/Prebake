package graalmc.util;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ArgFilesTest {
    @TempDir
    Path temp;

    @Test
    void quotesOnlyWhenNeeded() {
        assertEquals("-cp", ArgFiles.quote("-cp"));
        assertEquals("/a/b.jar:/c.jar", ArgFiles.quote("/a/b.jar:/c.jar"));
        assertEquals("\"/my server/a.jar\"", ArgFiles.quote("/my server/a.jar"));
        assertEquals("\"C:\\\\x\\\\y\"", ArgFiles.quote("C:\\x\\y"));
        assertEquals("\"say \\\"hi\\\"\"", ArgFiles.quote("say \"hi\""));
        assertEquals("\"\"", ArgFiles.quote(""));
    }

    /** The real test: the java launcher reads the file back into the same arguments. */
    @Test
    void javaLauncherReadsArgumentsBack() throws IOException, InterruptedException {
        List<String> args = List.of("plain", "/my server/a b.jar", "back\\slash", "quote\"inside", "it's", "#hash", "");

        Path source = temp.resolve("Echo.java");
        Files.writeString(source, """
                public class Echo {
                    public static void main(String[] args) {
                        for (String a : args) System.out.println("<" + a + ">");
                    }
                }
                """);
        // The launcher only expands @files before the main class, so the file holds the source file too.
        List<String> fileContent = new ArrayList<>();
        fileContent.add(source.toString());
        fileContent.addAll(args);
        Path argFile = temp.resolve("echo.args");
        Files.writeString(argFile, ArgFiles.format(fileContent));

        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Process process = new ProcessBuilder(java.toString(), "@" + argFile).redirectErrorStream(true).start();
        List<String> lines = process.inputReader().lines().toList();
        process.waitFor();

        List<String> expected = new ArrayList<>();
        for (String a : args) expected.add("<" + a + ">");
        assertEquals(expected, lines);
    }

    @Test
    void parseReadsBackWhatFormatWrites() {
        List<String> args = List.of("-cp", "/my server/a b.jar:/c.jar", "back\\slash", "quote\"inside", "it's", "#hash", "",
                "-Dx=1");
        assertEquals(args, ArgFiles.parse(ArgFiles.format(args)));
    }

    @Test
    void parseFollowsLauncherSyntax() {
        assertEquals(List.of("a", "b c", "d'e", "x\ty", "joined"),
                ArgFiles.parse("# comment line\n  a   'b c' \"d'e\"\n\"x\\ty\" # trailing comment\n\"jo\\\n    ined\""));
    }
}
