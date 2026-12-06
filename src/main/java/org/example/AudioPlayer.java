package org.example;

import javax.sound.sampled.*;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

public class AudioPlayer {
    private static final long MAX_TRACK_SIZE_BYTES = 150L * 1024 * 1024; // 150 MB limit
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);

    private final Map<String, Track> cachedTracks = new ConcurrentHashMap<>();
    private final Map<String, Object> chunkLocks = new ConcurrentHashMap<>();

    private final HttpClient client = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(CONNECT_TIMEOUT)
            .build();

    private final String token;

    private final ExecutorService preloadExecutor = Executors.newFixedThreadPool(3, r -> {
        Thread t = new Thread(r, "audio-preload");
        t.setDaemon(true);
        return t;
    });

    private volatile Track currentTrack;
    private volatile SourceDataLine currentLine;
    private volatile boolean isPlaying = false;
    private volatile boolean isPaused = false;
    private volatile float volume = 1.0f;

    private final Object statusLock = new Object();
    private volatile PlayerStatus status = PlayerStatus.UNKNOWN;
    private final List<Consumer<PlayerStatus>> statusListeners = new CopyOnWriteArrayList<>();

    private volatile boolean seekRequested = false;
    private volatile double targetSeekSeconds = 0;

    private final Object positionLock = new Object();
    private double seekOffsetSeconds = 0.0;
    private long lineStartMicros = 0L;
    private volatile boolean isSeeking = false;

    private final AtomicLong playbackGeneration = new AtomicLong(0);
    private volatile Thread playbackThread;

    public AudioPlayer() {
        this(null);
    }

    public AudioPlayer(String token) {
        this.token = token;
    }

    // Status a listenery

    public void addStatusListener(Consumer<PlayerStatus> listener) {
        statusListeners.add(listener);
    }

    public void removeStatusListener(Consumer<PlayerStatus> listener) {
        statusListeners.remove(listener);
    }

    public PlayerStatus getStatus() {
        return status;
    }

    private void setStatus(PlayerStatus newStatus) {
        synchronized (statusLock) {
            if (this.status == newStatus) {
                return;
            }
            this.status = newStatus;
        }
        for (Consumer<PlayerStatus> listener : statusListeners) {
            listener.accept(newStatus);
        }
    }

    public double getCurrentTimeSeconds() {
        if (!isPlaying) {
            return 0.0;
        }
        if (seekRequested || isSeeking) {
            return targetSeekSeconds;
        }
        SourceDataLine line = this.currentLine;
        if (line == null || !line.isOpen()) {
            return 0.0;
        }
        synchronized (positionLock) {
            long elapsedMicros = Math.max(0L, line.getMicrosecondPosition() - lineStartMicros);
            return seekOffsetSeconds + (elapsedMicros / 1_000_000.0);
        }
    }

    public void setVolume(float volume) {
        this.volume = Math.max(0.0f, Math.min(1.0f, volume));
        SourceDataLine line = this.currentLine;
        if (line != null && line.isOpen()) {
            applyVolume(line);
        }
    }

    public float getVolume() {
        return volume;
    }

    private void applyVolume(SourceDataLine line) {
        if (line.isControlSupported(FloatControl.Type.MASTER_GAIN)) {
            FloatControl gainControl = (FloatControl) line.getControl(FloatControl.Type.MASTER_GAIN);
            if (volume <= 0.0001f) {
                gainControl.setValue(gainControl.getMinimum());
            } else {
                float dB = (float) (20.0 * Math.log10(volume));
                dB = Math.max(gainControl.getMinimum(), Math.min(gainControl.getMaximum(), dB));
                gainControl.setValue(dB);
            }
        }
    }

    // Načítání a cache

    private URI validateAndParseUri(String url) {
        URI uri = URI.create(url);
        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("Unsupported URL: " + scheme);
        }
        return uri;
    }

    private HttpRequest.Builder createRequest(String url) {
        URI uri = validateAndParseUri(url);
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(uri)
                .timeout(REQUEST_TIMEOUT);

        if (token != null && !token.isBlank()) {
            builder.header("Authorization", "Bearer " + token);
        }
        return builder;
    }

    public void loadTrack(String id, String source) {
        Track track = new Track(id, source);
        if (cachedTracks.putIfAbsent(id, track) != null) {
            return;
        }

        preloadExecutor.submit(() -> {
            try {
                HttpRequest headReq = createRequest(source)
                        .method("HEAD", HttpRequest.BodyPublishers.noBody())
                        .build();
                HttpResponse<Void> headRes = client.send(headReq, HttpResponse.BodyHandlers.discarding());

                if (headRes.statusCode() != 200) {
                    System.err.println("Error in head: " + headRes.statusCode());
                    cachedTracks.remove(id, track);
                    return;
                }

                String acceptRanges = headRes.headers().firstValue("Accept-Ranges").orElse("none");
                long totalSize = headRes.headers().firstValueAsLong("Content-Length").orElse(-1L);

                if (totalSize <= 0 || totalSize > MAX_TRACK_SIZE_BYTES) {
                    System.err.println("Too large file: " + totalSize);
                    cachedTracks.remove(id, track);
                    return;
                }

                track.setAcceptRanges("bytes".equalsIgnoreCase(acceptRanges));
                track.setTotalSize(totalSize);

                byte[] firstChunk = getOrFetchChunk(track, 0);
                if (firstChunk == null) {
                    cachedTracks.remove(id, track);
                    return;
                }

                try (InputStream bis = new BufferedInputStream(new ByteArrayInputStream(firstChunk));
                     AudioInputStream audioIn = AudioSystem.getAudioInputStream(bis)) {
                    track.setFormat(audioIn.getFormat());
                }

                if (!isPlaying && (status == PlayerStatus.UNKNOWN || status == PlayerStatus.STOPPED)) {
                    setStatus(PlayerStatus.READY);
                }

                int totalChunks = track.getTotalChunks();
                for (int i = 1; i < totalChunks; i++) {
                    if (!cachedTracks.containsKey(id) || Thread.currentThread().isInterrupted()) {
                        break;
                    }
                    getOrFetchChunk(track, i);
                }
            } catch (Exception e) {
                cachedTracks.remove(id, track);
                e.printStackTrace();
            }
        });
    }

    private byte[] getOrFetchChunk(Track track, int chunkIndex) throws Exception {
        byte[] cached = track.getChunk(chunkIndex);
        if (cached != null) {
            return cached;
        }

        String lockKey = track.getId() + ":" + chunkIndex;
        Object lock = chunkLocks.computeIfAbsent(lockKey, k -> new Object());

        synchronized (lock) {
            try {
                cached = track.getChunk(chunkIndex);
                if (cached != null) {
                    return cached;
                }

                long startByte = (long) chunkIndex * Track.CHUNK_SIZE;
                if (startByte >= track.getTotalSize()) {
                    return null;
                }
                long endByte = Math.min(startByte + Track.CHUNK_SIZE - 1, track.getTotalSize() - 1);

                HttpRequest req = createRequest(track.getSource())
                        .header("Range", "bytes=" + startByte + "-" + endByte)
                        .GET()
                        .build();

                HttpResponse<byte[]> res = client.send(req, HttpResponse.BodyHandlers.ofByteArray());

                if (res.statusCode() == 206) {
                    byte[] data = res.body();
                    track.putChunk(chunkIndex, data);
                    return data;
                } else if (res.statusCode() == 200) {
                    byte[] fullBody = res.body();
                    if (fullBody.length > MAX_TRACK_SIZE_BYTES) {
                        throw new IOException("Response time out.");
                    }
                    track.setTotalSize(fullBody.length);
                    for (int offset = 0, idx = 0; offset < fullBody.length; offset += Track.CHUNK_SIZE, idx++) {
                        int end = Math.min(offset + Track.CHUNK_SIZE, fullBody.length);
                        track.putChunk(idx, Arrays.copyOfRange(fullBody, offset, end));
                    }
                    return track.getChunk(chunkIndex);
                }
                return null;
            } finally {
                chunkLocks.remove(lockKey, lock);
            }
        }
    }

    private int readBytes(Track track, long position, byte[] dest, int destOffset, int length) throws Exception {
        int totalRead = 0;
        while (totalRead < length && position < track.getTotalSize()) {
            int chunkIndex = (int) (position / Track.CHUNK_SIZE);
            int offsetInChunk = (int) (position % Track.CHUNK_SIZE);

            boolean needsDownload = track.getChunk(chunkIndex) == null;
            if (needsDownload && isPlaying && !isPaused) {
                setStatus(PlayerStatus.STALLED);
            }

            byte[] chunk = getOrFetchChunk(track, chunkIndex);

            if (needsDownload && isPlaying && !isPaused) {
                setStatus(PlayerStatus.PLAYING);
            }

            if (chunk == null || offsetInChunk >= chunk.length) break;

            int bytesToCopy = Math.min(length - totalRead, chunk.length - offsetInChunk);
            System.arraycopy(chunk, offsetInChunk, dest, destOffset + totalRead, bytesToCopy);

            totalRead += bytesToCopy;
            position += bytesToCopy;
        }
        return totalRead;
    }

    // Dekódování a přehrávání

    private AudioInputStream openDecodedStream(Track track) throws Exception {
        InputStream rawStream = new BufferedInputStream(new TrackInputStream(track), 65536);
        AudioInputStream baseStream = AudioSystem.getAudioInputStream(rawStream);
        AudioFormat baseFormat = baseStream.getFormat();

        int sampleSizeInBits = baseFormat.getSampleSizeInBits();
        if (sampleSizeInBits == AudioSystem.NOT_SPECIFIED || sampleSizeInBits <= 0) {
            sampleSizeInBits = 16;
        }

        int bytesPerSample = sampleSizeInBits / 8;
        AudioFormat decodedFormat = new AudioFormat(
                AudioFormat.Encoding.PCM_SIGNED,
                baseFormat.getSampleRate(),
                sampleSizeInBits,
                baseFormat.getChannels(),
                baseFormat.getChannels() * bytesPerSample,
                baseFormat.getSampleRate(),
                false
        );

        AudioInputStream pcmStream = AudioSystem.getAudioInputStream(decodedFormat, baseStream);

        DataLine.Info info = new DataLine.Info(SourceDataLine.class, decodedFormat);
        if (!AudioSystem.isLineSupported(info) && sampleSizeInBits != 16) {
            AudioFormat pcm16Format = new AudioFormat(
                    AudioFormat.Encoding.PCM_SIGNED,
                    baseFormat.getSampleRate(),
                    16,
                    baseFormat.getChannels(),
                    baseFormat.getChannels() * 2,
                    baseFormat.getSampleRate(),
                    false
            );
            pcmStream = AudioSystem.getAudioInputStream(pcm16Format, pcmStream);
        }

        return pcmStream;
    }

    private long skipPcmBytes(AudioInputStream pcmStream, long bytesToSkip, long myGen) throws IOException {
        byte[] discardBuffer = new byte[8192];
        long skipped = 0;
        while (skipped < bytesToSkip && isPlaying && !seekRequested && playbackGeneration.get() == myGen) {
            int toRead = (int) Math.min(discardBuffer.length, bytesToSkip - skipped);
            int read = pcmStream.read(discardBuffer, 0, toRead);
            if (read == -1) break;
            skipped += read;
        }
        return skipped;
    }

    public synchronized void play(String id) {
        if (isPaused && currentTrack != null && currentTrack.getId().equals(id)) {
            isPaused = false;
            setStatus(PlayerStatus.PLAYING);
            return;
        }
        if (isPlaying) {
            stop();
        }

        Track track = cachedTracks.get(id);
        if (track == null) {
            System.out.println("Track " + id + " is not fetched.");
            return;
        }

        long myGen = playbackGeneration.incrementAndGet();
        currentTrack = track;
        isPlaying = true;
        isPaused = false;
        seekRequested = false;

        playbackThread = new Thread(() -> {
            SourceDataLine line = null;
            AudioInputStream pcmStream = null;
            try {
                if (track.getFormat() == null) {
                    setStatus(PlayerStatus.STALLED);
                    while (track.getFormat() == null && isPlaying && playbackGeneration.get() == myGen) {
                        if (!cachedTracks.containsKey(id)) return;
                        Thread.sleep(50);
                    }
                }
                if (!isPlaying || playbackGeneration.get() != myGen) return;

                pcmStream = openDecodedStream(track);
                AudioFormat decodedFormat = pcmStream.getFormat();
                int frameSize = decodedFormat.getFrameSize();

                DataLine.Info info = new DataLine.Info(SourceDataLine.class, decodedFormat);
                line = (SourceDataLine) AudioSystem.getLine(info);
                line.open(decodedFormat);
                currentLine = line;
                applyVolume(line);

                line.start();
                synchronized (positionLock) {
                    seekOffsetSeconds = 0.0;
                    lineStartMicros = line.getMicrosecondPosition();
                }
                isSeeking = false;
                line.start();
                setStatus(PlayerStatus.PLAYING);

                byte[] buffer = new byte[4096 * frameSize];

                while (isPlaying && playbackGeneration.get() == myGen) {
                    waitIfPaused(line, myGen);
                    if (!isPlaying || playbackGeneration.get() != myGen) break;

                    if (seekRequested) {
                        double targetSec = targetSeekSeconds;
                        isSeeking = true;
                        seekRequested = false;
                        line.flush();

                        pcmStream.close();
                        pcmStream = openDecodedStream(track);

                        long targetBytes = (long) (Math.max(0, targetSec) * decodedFormat.getFrameRate() * frameSize);
                        targetBytes = (targetBytes / frameSize) * frameSize;
                        long skippedBytes = skipPcmBytes(pcmStream, targetBytes, myGen);

                        double actualSec = skippedBytes / (decodedFormat.getFrameRate() * frameSize);
                        synchronized (positionLock) {
                            seekOffsetSeconds = actualSec;
                            lineStartMicros = line.getMicrosecondPosition();
                        }
                        isSeeking = false;
                        continue;
                    }

                    int bytesRead = pcmStream.read(buffer, 0, buffer.length);
                    if (bytesRead == -1) break;

                    int validBytes = (bytesRead / frameSize) * frameSize;
                    if (validBytes > 0 && !seekRequested && playbackGeneration.get() == myGen) {
                        line.write(buffer, 0, validBytes);
                    }
                }

                if (isPlaying && playbackGeneration.get() == myGen) {
                    line.drain();
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                if (playbackGeneration.get() == myGen) {
                    e.printStackTrace();
                }
            } finally {
                if (pcmStream != null) {
                    try { pcmStream.close(); } catch (IOException ignored) {}
                }
                if (line != null) {
                    line.stop();
                    line.close();
                }
                if (playbackGeneration.get() == myGen) {
                    currentLine = null;
                    isPlaying = false;
                    isPaused = false;
                    isSeeking = false;
                    synchronized (positionLock) {
                        seekOffsetSeconds = 0.0;
                        lineStartMicros = 0L;
                    }
                    setStatus(PlayerStatus.STOPPED);
                }
            }
        }, "audio-playback-" + myGen);
        playbackThread.start();
    }

    public void seek(double seconds) {
        if (currentTrack == null || currentTrack.getFormat() == null) return;
        targetSeekSeconds = Math.max(0, seconds);
        seekRequested = true;
    }

    private void waitIfPaused(SourceDataLine line, long myGen) throws InterruptedException {
        if (isPaused) {
            line.stop();
            setStatus(PlayerStatus.PAUSED);
            while (isPaused && isPlaying && playbackGeneration.get() == myGen) {
                Thread.sleep(50);
            }
            if (isPlaying && playbackGeneration.get() == myGen) {
                line.start();
                setStatus(PlayerStatus.PLAYING);
            }
        }
    }

    public void pause() {
        if (isPlaying && !isPaused) {
            isPaused = true;
            setStatus(PlayerStatus.PAUSED);
        }
    }

    public synchronized void stop() {
        playbackGeneration.incrementAndGet();
        isPlaying = false;
        isPaused = false;
        Thread t = playbackThread;
        if (t != null) {
            t.interrupt();
            try {
                t.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        setStatus(PlayerStatus.STOPPED);
    }

    public void unload(String id) {
        cachedTracks.remove(id);
    }

    public void shutdown() {
        stop();
        preloadExecutor.shutdownNow();
        cachedTracks.clear();
    }

    private class TrackInputStream extends InputStream {
        private final Track track;
        private long pos = 0;

        TrackInputStream(Track track) {
            this.track = track;
        }

        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            int n = read(single, 0, 1);
            return (n == -1) ? -1 : (single[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (pos >= track.getTotalSize()) return -1;
            try {
                int read = readBytes(track, pos, b, off, len);
                if (read <= 0) return -1;
                pos += read;
                return read;
            } catch (Exception e) {
                throw new IOException("Error while loading chunk: ", e);
            }
        }
    }
}