package com.hotdev;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.util.LinkedHashMap;
import java.util.Map;

public final class Session {
    public final Map<String, Object> data;
    public final File file;

    public Session(File file, Map<String, Object> data) {
        this.file = file;
        this.data = data;
    }

    public static Session load(File file) {
        if (file == null || !file.isFile()) return new Session(file, new LinkedHashMap<String, Object>());
        try {
            Object v = Json.parse(Util.readText(file));
            if (v instanceof Map) return new Session(file, Json.asMap(v));
        } catch (Exception ignored) {
        }
        return new Session(file, new LinkedHashMap<String, Object>());
    }

    public boolean exists() {
        return data != null && !data.isEmpty();
    }

    public void save() {
        try {
            Util.writeTextAtomic(file, Json.stringify(data));
        } catch (IOException e) {
            throw new HotdevException(5, "Cannot write session file " + file + ": " + e.getMessage());
        }
    }

    public String str(String k, String def) {
        return Json.str(data, k, def);
    }

    public long lng(String k, long def) {
        return Json.longValue(data, k, def);
    }

    public int integer(String k, int def) {
        return Json.integer(data, k, def);
    }

    public boolean bool(String k, boolean def) {
        return Json.bool(data, k, def);
    }

    public void put(String k, Object v) {
        data.put(k, v);
    }

    public void remove(String k) {
        data.remove(k);
    }

    /** File-based exclusive lock for state-mutating commands. */
    public static final class Lock implements AutoCloseable {
        private final RandomAccessFile raf;
        private final FileChannel channel;
        private final FileLock lock;

        private Lock(RandomAccessFile raf, FileChannel channel, FileLock lock) {
            this.raf = raf;
            this.channel = channel;
            this.lock = lock;
        }

        public static Lock acquire(File lockFile) {
            try {
                File parent = lockFile.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
                FileChannel ch = raf.getChannel();
                FileLock l = ch.tryLock();
                if (l == null) {
                    raf.close();
                    throw new HotdevException(5, "Another hotdev operation is in progress (lock: " + lockFile + ")");
                }
                return new Lock(raf, ch, l);
            } catch (HotdevException e) {
                throw e;
            } catch (Exception e) {
                throw new HotdevException(5, "Cannot acquire lock " + lockFile + ": " + e.getMessage());
            }
        }

        @Override
        public void close() {
            try { lock.release(); } catch (Exception ignored) {}
            try { channel.close(); } catch (Exception ignored) {}
            try { raf.close(); } catch (Exception ignored) {}
        }
    }
}
