package org.taskplan.cli.runner;

import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * Writes a log with the credentials of URLs ({@code scheme://user:password@host}) replaced. It passes on whole lines, so
 * that a URL split between two writes is still found: the last line comes out on {@link #close}.
 */
final class MaskingOutputStream extends FilterOutputStream {

    /** A longer line is passed on in pieces. */
    private static final int MAX_LINE = 64 * 1024;

    private static final Pattern USER_INFO = Pattern.compile("(?<=://)[^/\\s'\"`]*@");

    private final ByteArrayOutputStream line = new ByteArrayOutputStream();

    MaskingOutputStream(OutputStream out) {
        super(out);
    }

    static String mask(String text) {
        return USER_INFO.matcher(text).replaceAll("***@");
    }

    @Override
    public synchronized void write(int b) throws IOException {
        line.write(b);
        if (b == '\n' || b == '\r' || line.size() >= MAX_LINE) {
            emit();
        }
    }

    @Override
    public synchronized void write(byte[] bytes, int offset, int length) throws IOException {
        for (int i = offset; i < offset + length; i++) {
            write(bytes[i]);
        }
    }

    @Override
    public synchronized void close() throws IOException {
        emit();
        super.close();
    }

    private void emit() throws IOException {
        // ISO 8859-1 keeps every byte as it is.
        out.write(mask(line.toString(StandardCharsets.ISO_8859_1)).getBytes(StandardCharsets.ISO_8859_1));
        line.reset();
    }
}
