package io.github.minelzu.wgpu_mcsave_viewer.bridge;

import io.github.minelzu.wgpu_mcsave_viewer.ProjectArgos;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Keeps one WebSocket to the gateway's {@code /bridge} endpoint open, for as long as a server runs.
 *
 * <p>The game thread never writes to the socket: it offers encoded messages to a bounded queue and a
 * separate writer thread drains it. When the queue is full the message is dropped and the caller is
 * told, so it can schedule a fresh Section snapshot instead of stalling a tick.
 */
public final class BridgeClient implements AutoCloseable {
    /** What the gateway asks for; called on the WebSocket reader thread. */
    public interface Listener {
        void onWatches(int generation, long[] columns);

        void onSectionRequest(int x, int y, int z);
    }

    private static final int QUEUE_CAPACITY = 4096;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final long RECONNECT_MILLIS = 2000;

    private final URI uri;
    private final Supplier<List<byte[]>> handshake;
    private final Listener listener;
    private final ArrayBlockingQueue<byte[]> outbound = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "argos-bridge-connect");
        thread.setDaemon(true);
        return thread;
    });
    private final Thread writer;

    private volatile WebSocket socket;
    private volatile boolean closing;
    private final ByteArrayOutputStream incoming = new ByteArrayOutputStream();

    public BridgeClient(URI uri, Supplier<List<byte[]>> handshake, Listener listener) {
        this.uri = uri;
        this.handshake = handshake;
        this.listener = listener;
        this.writer = new Thread(this::writeLoop, "argos-bridge-writer");
        this.writer.setDaemon(true);
    }

    public void start() {
        writer.start();
        scheduler.scheduleWithFixedDelay(this::connectIfNeeded, 0, RECONNECT_MILLIS, TimeUnit.MILLISECONDS);
    }

    /** Queues one encoded message; {@code false} means the queue is full and it was dropped. */
    public boolean send(byte[] message) {
        return outbound.offer(message);
    }

    @Override
    public void close() {
        closing = true;
        scheduler.shutdownNow();
        writer.interrupt();
        WebSocket current = socket;
        socket = null;
        if (current != null) {
            current.abort();
        }
    }

    private void writeLoop() {
        while (!closing) {
            try {
                byte[] message = outbound.peek();
                if (message == null) {
                    Thread.sleep(20);
                    continue;
                }
                WebSocket current = socket;
                if (current == null) {
                    Thread.sleep(100);
                    continue;
                }
                outbound.poll();
                current.sendBinary(ByteBuffer.wrap(message), true).join();
            } catch (InterruptedException interrupted) {
                return;
            } catch (RuntimeException failed) {
                socket = null;
            }
        }
    }

    private void connectIfNeeded() {
        if (closing || socket != null) {
            return;
        }
        try {
            http.newWebSocketBuilder()
                    .connectTimeout(CONNECT_TIMEOUT)
                    .buildAsync(uri, new Reader())
                    .whenComplete((webSocket, error) -> {
                        if (error != null || closing) {
                            return;
                        }
                        socket = webSocket;
                        outbound.clear();
                        List<byte[]> frames = handshake.get();
                        for (byte[] frame : frames) {
                            outbound.offer(frame);
                        }
                    });
        } catch (RuntimeException failed) {
            ProjectArgos.LOGGER.debug("bridge connect failed", failed);
        }
    }

    private final class Reader implements WebSocket.Listener {
        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            byte[] chunk = new byte[data.remaining()];
            data.get(chunk);
            incoming.write(chunk, 0, chunk.length);
            if (last) {
                byte[] message = incoming.toByteArray();
                incoming.reset();
                try {
                    switch (BridgeWire.decode(message)) {
                        case BridgeWire.Watches watches -> listener.onWatches(watches.generation(), watches.columns());
                        case BridgeWire.SectionRequest request ->
                                listener.onSectionRequest(request.x(), request.y(), request.z());
                    }
                } catch (RuntimeException failed) {
                    ProjectArgos.LOGGER.warn("bridge message rejected: {}", failed.getMessage());
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            socket = null;
            incoming.reset();
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            socket = null;
            incoming.reset();
            ProjectArgos.LOGGER.debug("bridge connection lost", error);
        }
    }
}
