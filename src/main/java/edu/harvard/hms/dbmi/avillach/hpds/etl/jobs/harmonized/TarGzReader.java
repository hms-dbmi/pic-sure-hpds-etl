package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized;

import edu.harvard.hms.dbmi.avillach.hpds.etl.core.exception.DataException;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.zip.GZIPInputStream;

/**
 * Extracts the regular files of a {@code .tar.gz} (ustar, with GNU long names and pax headers
 * skipped) whose base name {@code wanted} accepts, flat into a directory. Just enough for the DCC
 * release tarballs, so the job needs no archive library. Directories, links and the rest are skipped.
 */
final class TarGzReader {

    private static final int BLOCK = 512;

    private TarGzReader() {
    }

    /** @return the extracted files, in archive order */
    static List<Path> extract(Path tarGz, Path targetDir, Predicate<String> wanted) throws IOException {
        List<Path> extracted = new ArrayList<>();
        Files.createDirectories(targetDir);
        try (InputStream in = new BufferedInputStream(new GZIPInputStream(Files.newInputStream(tarGz), 1 << 16), 1 << 16)) {
            byte[] header = new byte[BLOCK];
            String longName = null;
            while (readBlock(in, header)) {
                if (isZeroBlock(header)) {
                    break;   // end of archive
                }
                String name = longName != null ? longName : name(header);
                longName = null;
                long size = octal(header, 124, 12);
                char type = (char) header[156];
                long padded = (size + BLOCK - 1) / BLOCK * BLOCK;
                if (type == 'L') {
                    // GNU long name: the next entry's name is this entry's data.
                    byte[] data = in.readNBytes((int) padded);
                    longName = cString(data, 0, (int) size);
                    continue;
                }
                String base = name.substring(name.lastIndexOf('/') + 1);
                if ((type == '0' || type == '\0') && !base.isEmpty() && wanted.test(base)) {
                    Path out = targetDir.resolve(base);
                    Files.copy(new BoundedInputStream(in, size), out, StandardCopyOption.REPLACE_EXISTING);
                    skipFully(in, padded - size);
                    extracted.add(out);
                } else {
                    skipFully(in, padded);
                }
            }
        } catch (IOException e) {
            throw new DataException("Could not read " + tarGz.getFileName() + " as a .tar.gz: " + e.getMessage(), e);
        }
        return extracted;
    }

    private static boolean readBlock(InputStream in, byte[] block) throws IOException {
        int n = in.readNBytes(block, 0, BLOCK);
        if (n == 0) {
            return false;
        }
        if (n < BLOCK) {
            throw new IOException("truncated tar header");
        }
        return true;
    }

    private static boolean isZeroBlock(byte[] b) {
        for (byte x : b) {
            if (x != 0) {
                return false;
            }
        }
        return true;
    }

    /** ustar name, with its prefix field when set. */
    private static String name(byte[] h) {
        String name = cString(h, 0, 100);
        boolean ustar = new String(h, 257, 5, StandardCharsets.US_ASCII).equals("ustar");
        String prefix = ustar ? cString(h, 345, 155) : "";
        return prefix.isEmpty() ? name : prefix + "/" + name;
    }

    private static String cString(byte[] b, int off, int len) {
        int end = off;
        while (end < off + len && b[end] != 0) {
            end++;
        }
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    private static long octal(byte[] b, int off, int len) throws IOException {
        if ((b[off] & 0x80) != 0) {
            throw new IOException("base-256 sizes (entries over 8 GiB) are not supported");
        }
        String s = cString(b, off, len).trim();
        return s.isEmpty() ? 0 : Long.parseLong(s, 8);
    }

    private static void skipFully(InputStream in, long n) throws IOException {
        long left = n;
        while (left > 0) {
            long skipped = in.skip(left);
            if (skipped <= 0) {
                if (in.read() < 0) {
                    throw new IOException("truncated tar entry");
                }
                skipped = 1;
            }
            left -= skipped;
        }
    }

    /** Reads at most {@code limit} bytes of {@code in}, leaving it open. */
    private static final class BoundedInputStream extends InputStream {
        private final InputStream in;
        private long left;

        BoundedInputStream(InputStream in, long limit) {
            this.in = in;
            this.left = limit;
        }

        @Override
        public int read() throws IOException {
            if (left <= 0) {
                return -1;
            }
            int b = in.read();
            if (b >= 0) {
                left--;
            }
            return b;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            if (left <= 0) {
                return -1;
            }
            int n = in.read(buf, off, (int) Math.min(len, left));
            if (n > 0) {
                left -= n;
            } else if (n < 0) {
                throw new IOException("truncated tar entry");
            }
            return n;
        }

        @Override
        public void close() {
            // the archive stream stays open for the next entry
        }
    }
}
