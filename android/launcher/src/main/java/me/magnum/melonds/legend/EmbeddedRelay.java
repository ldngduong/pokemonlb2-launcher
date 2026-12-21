package me.magnum.melonds.legend;

import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

final class EmbeddedRelay extends Thread {
    private static final int MAX_PAYLOAD = 1536;
    private final File root;
    private volatile Channel controlChannel;
    private volatile Channel battleChannel;

    EmbeddedRelay(File root) {
        super("legend-embedded-network");
        this.root = root;
    }

    @Override public void run() {
        try (Channel control = new Channel(root, 1); Channel battle = new Channel(root, 2)) {
            controlChannel = control;
            battleChannel = battle;
            while (!isInterrupted()) {
                control.poll();
                battle.poll();
                Thread.sleep(10);
            }
        } catch (InterruptedException stopped) {
            interrupt();
        } catch (IOException error) {
            Log.e("EmbeddedDraStic", "Relay stopped", error);
        } finally {
            controlChannel = null;
            battleChannel = null;
        }
    }

    boolean hasOpenConnection() {
        Channel control = controlChannel;
        Channel battle = battleChannel;
        return (control != null && control.socket != null) || (battle != null && battle.socket != null);
    }

    private static final class Channel implements AutoCloseable {
        private final RandomAccessFile tx;
        private final RandomAccessFile rx;
        private final byte[] request = new byte[16 + MAX_PAYLOAD];
        private final byte[] received = new byte[MAX_PAYLOAD];
        private int lastSession, lastTicket;
        private volatile Socket socket;

        Channel(File root, int slot) throws IOException {
            String stem = "legend-private-" + slot;
            tx = new RandomAccessFile(new File(root, stem + ".tx"), "rw");
            try {
                rx = new RandomAccessFile(new File(root, stem + ".rx"), "rw");
            } catch (IOException error) {
                tx.close();
                throw error;
            }
            tx.setLength(0);
            rx.setLength(0);
        }

        void poll() throws IOException {
            tx.seek(0);
            int available = tx.read(request);
            if (available < 16) return;
            ByteBuffer message = ByteBuffer.wrap(request).order(ByteOrder.LITTLE_ENDIAN);
            int session = message.getInt(), ticket = message.getInt(), op = message.getInt(), size = message.getInt();
            if (size < 0 || size > MAX_PAYLOAD || op < 1 || op > 4
                    || (op == 2 && size > available - 16)
                    || (session == lastSession && ticket == lastTicket)) return;
            int result = 0;
            byte[] data = null;
            try {
                if (op == 1) {
                    closeSocket();
                    socket = new Socket();
                    socket.connect(new InetSocketAddress("160.250.180.113", 443), 3500);
                    socket.setTcpNoDelay(true);
                    socket.setSoTimeout(15);
                    Log.i("EmbeddedDraStic", "TCP connected from embedded core");
                } else if (op == 4) {
                    closeSocket();
                } else if (socket == null || session != lastSession) {
                    result = -76;
                } else if (op == 2) {
                    socket.getOutputStream().write(request, 16, size);
                    result = size;
                } else if (size != 0) {
                    result = Math.max(0, socket.getInputStream().read(received, 0, size));
                    if (result != 0) data = Arrays.copyOf(received, result);
                }
            } catch (SocketTimeoutException error) {
                result = op == 3 ? -6 : -76;
                if (op != 3) closeSocket();
            } catch (IOException error) {
                result = -76;
                closeSocket();
            }
            byte[] answer = new byte[16 + (data == null ? 0 : data.length)];
            ByteBuffer out = ByteBuffer.wrap(answer).order(ByteOrder.LITTLE_ENDIAN);
            out.putInt(session).putInt(ticket).putInt(result).putInt(answer.length - 16);
            if (data != null) out.put(data);
            rx.seek(0);
            rx.write(answer);
            lastSession = session;
            lastTicket = ticket;
        }

        private void closeSocket() {
            if (socket == null) return;
            try { socket.close(); } catch (IOException ignored) {}
            socket = null;
        }

        @Override public void close() throws IOException {
            closeSocket();
            try { tx.close(); } finally { rx.close(); }
        }
    }
}
