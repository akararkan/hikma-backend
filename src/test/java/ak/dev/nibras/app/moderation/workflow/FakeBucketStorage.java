package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.research.service.S3StorageService;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentSkipListSet;

/** An in-memory bucket with list / copy / delete — enough for the quarantine vault. Can be told to "lose" deletes. */
class FakeBucketStorage implements S3StorageService {

    final TreeMap<String, byte[]> objects = new TreeMap<>();
    final Set<String> undeletable = new ConcurrentSkipListSet<>();
    boolean failCopies;

    void put(String key, String body) { objects.put(key, body.getBytes()); }
    boolean has(String key) { return objects.containsKey(key); }

    @Override public boolean supportsObjectMove() { return true; }

    @Override public List<StoredObject> list(String prefix, int maxKeys) {
        List<StoredObject> out = new ArrayList<>();
        for (var e : objects.subMap(prefix, prefix + Character.MAX_VALUE).entrySet()) {
            out.add(new StoredObject(e.getKey(), e.getValue().length, 0));
            if (out.size() >= maxKeys) break;
        }
        return out;
    }

    @Override public void copyObject(String src, String dst) {
        if (failCopies) throw new IllegalStateException("storage unreachable");
        byte[] v = objects.get(src);
        if (v == null) throw new IllegalStateException("no such key " + src);
        objects.put(dst, v.clone());
    }

    @Override public void delete(String key) { if (!undeletable.contains(key)) objects.remove(key); }

    @Override public String upload(MultipartFile file, String prefix) { throw new UnsupportedOperationException(); }
    @Override public String getPublicUrl(String s3Key) { return "/api/v1/media/" + s3Key; }
    @Override public String getPreSignedUrl(String s3Key, int expiryMinutes) { throw new UnsupportedOperationException(); }
    @Override public S3ObjectStream getObject(String s3Key) { throw new UnsupportedOperationException(); }
}
