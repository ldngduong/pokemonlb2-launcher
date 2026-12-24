package me.magnum.melonds.legend;

import static me.magnum.melonds.legend.TranslationKt.tr;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

final class DraSticGameFiles {
    private static final int RAW_SAVE_SIZE = 0x80000;
    private static final int FOOTER_SIZE = 122;
    private static final byte[] SAVE_MARKER = "|-DESMUME SAVE-|".getBytes(StandardCharsets.US_ASCII);

    private DraSticGameFiles() {}

    static File stageUnadaptedRom(File source, File target, byte[] sha) throws IOException {
        if (source.length() < 0x200) throw new IOException(tr("Tệp ROM chưa đầy đủ."));
        if (target.length() == source.length() && MessageDigest.isEqual(sha, digest(target))) return target;
        File pending = File.createTempFile("legend-drastic-", ".tmp", target.getParentFile());
        try {
            copy(source, pending);
            if (!MessageDigest.isEqual(sha, digest(pending)) || !pending.renameTo(target)) {
                throw new IOException(tr("Không thể chuẩn bị ROM DraStic."));
            }
            return target;
        } finally {
            pending.delete();
        }
    }

    static File prepareRom(File source, File destination, InputStream patch) throws IOException {
        try (DataInputStream input = new DataInputStream(patch)) {
            if (input.readInt() != 0x4c424431) throw new IOException(tr("Bản vá DraStic không hợp lệ."));
            long size = input.readLong();
            byte[] before = new byte[32];
            byte[] after = new byte[32];
            input.readFully(before);
            input.readFully(after);
            if (source.length() != size || !MessageDigest.isEqual(before, digest(source))) {
                throw new IOException(tr("Chưa có bản vá DraStic cho ROM này."));
            }
            if (destination.length() == size && MessageDigest.isEqual(after, digest(destination))) {
                return destination;
            }
            File pending = File.createTempFile("legend-drastic-", ".tmp", destination.getParentFile());
            try {
                copy(source, pending);
                int count = input.readUnsignedShort();
                long previousEnd = 0;
                try (RandomAccessFile output = new RandomAccessFile(pending, "rw")) {
                    for (int i = 0; i < count; i++) {
                        long offset = input.readLong();
                        int length = input.readUnsignedShort();
                        if (length == 0 || offset < previousEnd || offset > size - length) {
                            throw new IOException(tr("Bản vá DraStic không hợp lệ."));
                        }
                        byte[] data = new byte[length];
                        input.readFully(data);
                        output.seek(offset);
                        output.write(data);
                        previousEnd = offset + length;
                    }
                    output.getFD().sync();
                }
                if (input.read() != -1 || !MessageDigest.isEqual(after, digest(pending))) {
                    throw new IOException(tr("ROM DraStic không khớp mã kiểm tra."));
                }
                if (!pending.renameTo(destination)) throw new IOException(tr("Không thể ghi ROM DraStic."));
                return destination;
            } finally {
                pending.delete();
            }
        }
    }

    static byte[] readSave(InputStream source) throws IOException {
        if (source == null) throw new IOException(tr("Không thể đọc save."));
        try (DataInputStream input = new DataInputStream(source)) {
            byte[] data = new byte[RAW_SAVE_SIZE];
            input.readFully(data);
            int first = input.read();
            if (first != -1) {
                byte[] footer = new byte[FOOTER_SIZE];
                footer[0] = (byte) first;
                input.readFully(footer, 1, footer.length - 1);
                if (input.read() != -1 || !Arrays.equals(SAVE_MARKER,
                        Arrays.copyOfRange(footer, footer.length - SAVE_MARKER.length, footer.length))) {
                    throw new IOException(tr("Định dạng save DraStic không hợp lệ."));
                }
            }
            if (!validBlock(data, 0) && !validBlock(data, 0x26000)) {
                throw new IOException(tr("Save không có bản ghi hợp lệ của Pokémon Black 2."));
            }
            return data;
        }
    }

    // Import can recover a single valid copy. Publishing a new session is stricter:
    // never replace a known good save while the other copy is mid-write.
    static byte[] readWorkingSave(InputStream source) throws IOException {
        byte[] data = readSave(source);
        for (int base = 0; base <= 0x26000; base += 0x26000) {
            if (validBlock(data, base)) continue;
            byte empty = data[base];
            int i = base;
            if (empty == 0 || empty == (byte) 0xff) {
                while (i < base + 0x26000 && data[i] == empty) i++;
            }
            if (i != base + 0x26000) {
                throw new IOException(tr("Bản lưu đang ghi hoặc chưa hoàn chỉnh."));
            }
        }
        return data;
    }

    static void writeSave(File destination, byte[] data) throws IOException {
        File pending = File.createTempFile("legend-save-", ".tmp", destination.getParentFile());
        try {
            try (FileOutputStream output = new FileOutputStream(pending)) {
                output.write(data);
                output.getFD().sync();
            }
            if (!pending.renameTo(destination)) throw new IOException(tr("Không thể ghi save."));
        } finally {
            pending.delete();
        }
    }

    static byte[] digest(byte[] data) {
        return sha256().digest(data);
    }

    static byte[] digest(File file) throws IOException {
        MessageDigest hash = sha256();
        byte[] buffer = new byte[1024 * 1024];
        try (FileInputStream input = new FileInputStream(file)) {
            int n;
            while ((n = input.read(buffer)) != -1) hash.update(buffer, 0, n);
        }
        return hash.digest();
    }

    static String hex(byte[] data) {
        char[] alphabet = "0123456789abcdef".toCharArray();
        char[] result = new char[data.length * 2];
        for (int i = 0; i < data.length; i++) {
            result[i * 2] = alphabet[(data[i] & 0xff) >>> 4];
            result[i * 2 + 1] = alphabet[data[i] & 0x0f];
        }
        return new String(result);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new AssertionError(unavailable);
        }
    }

    private static void copy(File source, File destination) throws IOException {
        byte[] buffer = new byte[1024 * 1024];
        try (FileInputStream input = new FileInputStream(source);
             FileOutputStream output = new FileOutputStream(destination)) {
            int n;
            while ((n = input.read(buffer)) != -1) output.write(buffer, 0, n);
        }
    }

    // BW2 stores a CRC next to each block and a copy in the save directory.
    private static final int[] BLOCK_LENGTHS = {
            0x3e0, 0xff0, 0xff0, 0xff0, 0xff0, 0xff0, 0xff0, 0xff0, 0xff0,
            0xff0, 0xff0, 0xff0, 0xff0, 0xff0, 0xff0, 0xff0, 0xff0, 0xff0,
            0xff0, 0xff0, 0xff0, 0xff0, 0xff0, 0xff0, 0xff0, 0x9ec, 0x534,
            0xb0, 0xa8, 0x1338, 0x7c4, 0xd54, 0x94, 0x658, 0xa94, 0x1ac,
            0x3ec, 0x5c, 0x1e0, 0xa8, 0x460, 0x1400, 0x2a4, 0xe0, 0x34c,
            0x4e0, 0xf8, 0x2fc, 0x94, 0x35c, 0x1d4, 0x1e0, 0xf0, 0x1b4,
            0x4dc, 0x34, 0x3c, 0x1ac, 0xb90, 0xac, 0x850, 0x284, 0x10,
            0xa8, 0x16c, 0x80, 0xfc, 0x16a8, 0x498, 0x60, 0xfc, 0x3e4,
            0xf0
    };

    static boolean validBlock(byte[] data, int base) {
        int table = base + 0x25f00;
        if (base < 0 || base > data.length - 0x26000 ||
                !hasChecksum(data, table, 0x94, table + 0xa2)) return false;
        int pos = base;
        for (int i = 0; i < BLOCK_LENGTHS.length; i++) {
            int size = BLOCK_LENGTHS[i];
            int check = pos + size + 2;
            int mirror = table + i * 2;
            if (data[check] != data[mirror] || data[check + 1] != data[mirror + 1] ||
                    !hasChecksum(data, pos, size, check)) return false;
            pos = (pos + size + 4 + 255) & ~255;
        }
        return pos == table;
    }

    static byte[] batteryDigest(File save) throws IOException {
        if (!save.exists() || save.length() == 0) return digest(new byte[0]);
        return digest(readWorkingSave(new FileInputStream(save)));
    }

    static byte[] statePair(File state, byte[] battery) throws IOException {
        MessageDigest pair = sha256();
        pair.update(digest(state));
        return pair.digest(battery);
    }

    static boolean matchesPair(File file, byte[] expected) throws IOException {
        if (file.length() != expected.length) return false;
        byte[] actual = new byte[expected.length];
        try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
            in.readFully(actual);
            return in.read() == -1 && MessageDigest.isEqual(expected, actual);
        }
    }

    private static boolean hasChecksum(byte[] data, int offset, int length, int check) {
        int crc = 0xffff;
        for (int i = offset; i < offset + length; i++) {
            crc ^= (data[i] & 0xff) << 8;
            for (int bit = 0; bit < 8; bit++) {
                crc = ((crc << 1) ^ ((crc & 0x8000) != 0 ? 0x1021 : 0)) & 0xffff;
            }
        }
        return crc == ((data[check] & 0xff) | (data[check + 1] & 0xff) << 8);
    }
}
