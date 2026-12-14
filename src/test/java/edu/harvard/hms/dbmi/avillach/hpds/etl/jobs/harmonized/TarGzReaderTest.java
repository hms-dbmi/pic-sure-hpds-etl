package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

class TarGzReaderTest {

    @TempDir
    Path tmp;

    /** A ustar archive of the given entries: name, type, content. */
    static byte[] tarGz(Object[]... entries) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (OutputStream gz = new GZIPOutputStream(bytes)) {
            for (Object[] e : entries) {
                byte[] data = ((String) e[2]).getBytes(StandardCharsets.UTF_8);
                gz.write(header((String) e[0], (char) e[1], data.length));
                gz.write(data);
                gz.write(new byte[(512 - data.length % 512) % 512]);
            }
            gz.write(new byte[1024]);
        }
        return bytes.toByteArray();
    }

    static byte[] header(String name, char type, long size) {
        byte[] h = new byte[512];
        put(h, 0, name);
        put(h, 100, "0000644");
        put(h, 124, String.format("%011o", size));
        put(h, 148, "        ");
        h[156] = (byte) type;
        put(h, 257, "ustar");
        put(h, 263, "00");
        long sum = 0;
        for (byte b : h) {
            sum += b & 0xff;
        }
        put(h, 148, String.format("%06o", sum));
        return h;
    }

    private static void put(byte[] h, int off, String s) {
        byte[] b = s.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(b, 0, h, off, b.length);
    }

    @Test
    void extracts_the_wanted_regular_files_flat_and_skips_the_rest() throws IOException {
        String longName = "release/" + "x".repeat(120) + "_eav.txt";
        Path archive = tmp.resolve("r.tar.gz");
        Files.write(archive, tarGz(
                new Object[] {"release/", '5', ""},
                new Object[] {"release/a_eav.txt", '0', "h\nline1\n"},
                new Object[] {"release/notes.md", '0', "skip me"},
                new Object[] {"././@LongLink", 'L', longName + "\0"},
                new Object[] {"truncated-name", '0', "long\n"},
                new Object[] {"release/b_variable_DD.txt", '0', "x".repeat(700)}));

        var files = TarGzReader.extract(archive, tmp.resolve("out"), n -> n.endsWith("eav.txt") || n.endsWith("_DD.txt"));

        assertThat(files).extracting(p -> p.getFileName().toString())
                .containsExactly("a_eav.txt", "x".repeat(120) + "_eav.txt", "b_variable_DD.txt");
        assertThat(tmp.resolve("out/a_eav.txt")).hasContent("h\nline1");
        assertThat(Files.size(tmp.resolve("out/b_variable_DD.txt"))).isEqualTo(700);
        assertThat(tmp.resolve("out/notes.md")).doesNotExist();
    }
}
