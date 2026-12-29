package org.ggp.tiltyard;

import com.google.cloud.storage.Blob;
import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.StorageOptions;
import java.util.Optional;

/**
 * Storage abstraction for uploaded player avatars (replaces retired App Engine Blobstore/Images API).
 */
public interface AvatarStorage {
    void put(String objectKey, String contentType, byte[] bytes);

    Optional<StoredAvatar> get(String objectKey);

    void delete(String objectKey);

    record StoredAvatar(String contentType, byte[] bytes) {}

    final class GcsAvatarStorage implements AvatarStorage {
        private final Storage storage;
        private final String bucketName;

        public GcsAvatarStorage(String bucketName) {
            this.storage = StorageOptions.getDefaultInstance().getService();
            this.bucketName = bucketName;
        }

        @Override
        public void put(String objectKey, String contentType, byte[] bytes) {
            BlobInfo info = BlobInfo.newBuilder(BlobId.of(bucketName, objectKey))
                .setContentType(contentType)
                .setCacheControl("public, max-age=86400")
                .build();
            storage.create(info, bytes);
        }

        @Override
        public Optional<StoredAvatar> get(String objectKey) {
            if (objectKey == null || objectKey.isBlank()) {
                return Optional.empty();
            }
            Blob blob = storage.get(BlobId.of(bucketName, objectKey));
            if (blob == null || !blob.exists()) {
                return Optional.empty();
            }
            String contentType = blob.getContentType() != null ? blob.getContentType() : "application/octet-stream";
            return Optional.of(new StoredAvatar(contentType, blob.getContent()));
        }

        @Override
        public void delete(String objectKey) {
            if (objectKey == null || objectKey.isBlank()) {
                return;
            }
            storage.delete(BlobId.of(bucketName, objectKey));
        }
    }
}
