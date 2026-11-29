package org.example;

import javax.sound.sampled.AudioFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class Track {
    // 256 KB
    public static final int CHUNK_SIZE = 256 * 1024;

    private final String id;
    private final String source;
    private boolean acceptRanges;
    private long totalSize = -1;

    private volatile AudioFormat format;
    private volatile int headerSize = 44;

    private final Map<Integer, byte[]> chunks = new ConcurrentHashMap<>();

    public Track(String id, String source) {
        this.id = id;
        this.source = source;
    }

    public String getId() { return id; }
    public String getSource() { return source; }

    public boolean isAcceptRanges() { return acceptRanges; }
    public void setAcceptRanges(boolean acceptRanges) { this.acceptRanges = acceptRanges; }

    public long getTotalSize() { return totalSize; }
    public void setTotalSize(long totalSize) { this.totalSize = totalSize; }

    public AudioFormat getFormat() { return format; }
    public void setFormat(AudioFormat format) { this.format = format; }

    public int getHeaderSize() { return headerSize; }
    public void setHeaderSize(int headerSize) { this.headerSize = headerSize; }

    public byte[] getChunk(int index) { return chunks.get(index); }
    public void putChunk(int index, byte[] data) { chunks.put(index, data); }

    public int getTotalChunks() {
        if (totalSize <= 0) return 0;
        return (int) Math.ceil((double) totalSize / CHUNK_SIZE);
    }

    public boolean isFullyCached() {
        return totalSize > 0 && chunks.size() >= getTotalChunks();
    }
}