package com.github.peacockxt.infrastructure.storage;

import com.github.peacockxt.models.customexception.BusinessLogicException;
import io.minio.MinioClient;
import io.minio.PostPolicy;
import io.minio.RemoveObjectArgs;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
@Slf4j
public class PublicStorageUploader {

    public static final String ALLOWED_CONTENT_TYPE = "image/webp";
    public static final long AVATAR_MAX_FILE_SIZE = 5L * 1024 * 1024; // 5 MB
    public static final long EMOJI_MAX_FILE_SIZE = 1024L * 1024;      // 1 MB

    private static final String CONTENT_TYPE_FIELD = "Content-Type";
    private static final String OBJECT_KEY_FIELD = "key";
    private static final String UPLOAD_URL_FIELD = "uploadUrl";
    private static final String META_TYPE_FIELD = "x-amz-meta-type";
    private static final String META_TICKET_FIELD = "x-amz-meta-ticket";
    private static final int POLICY_EXPIRATION_MINUTES = 30;
    private static final long MIN_FILE_SIZE = 1L;

    private final MinioClient minioClient;

    @Value("${minio.public.bucket-name}")
    private String bucketName;

    @Value("${minio.public-base-url:}")
    private String publicBaseUrl;

    public PublicStorageUploader(MinioClient minioClient) {
        this.minioClient = minioClient;
    }

    public String getBucketName() {
        return bucketName;
    }

    /**
     * Generates a strictly locked PostPolicy formData payload for WebP uploads to the public bucket.
     */
    public Map<String, String> getUploadPolicy(String objectKey, String metaType, String ticketId, long maxFileSize) {
        try {
            PostPolicy policy = buildUploadPolicy(objectKey, metaType, ticketId, maxFileSize);
            Map<String, String> formData = new LinkedHashMap<>(minioClient.getPresignedPostFormData(policy));
            formData.put(OBJECT_KEY_FIELD, objectKey);
            formData.put(CONTENT_TYPE_FIELD, ALLOWED_CONTENT_TYPE);
            formData.put(META_TYPE_FIELD, metaType);
            formData.put(META_TICKET_FIELD, ticketId);
            formData.put(UPLOAD_URL_FIELD, normalizeBaseUrl(publicBaseUrl) + "/" + bucketName);
            return formData;
        } catch (Exception exception) {
            throw new RuntimeException("Failed to generate public upload policy: " + exception.getMessage(), exception);
        }
    }

    private PostPolicy buildUploadPolicy(String objectKey, String metaType, String ticketId, long maxFileSize) {
        ZonedDateTime expiration = ZonedDateTime.now().plusMinutes(POLICY_EXPIRATION_MINUTES);
        PostPolicy policy = new PostPolicy(bucketName, expiration);
        policy.addEqualsCondition(OBJECT_KEY_FIELD, objectKey);
        policy.addEqualsCondition(CONTENT_TYPE_FIELD, ALLOWED_CONTENT_TYPE);
        policy.addEqualsCondition(META_TYPE_FIELD, metaType);
        policy.addEqualsCondition(META_TICKET_FIELD, ticketId);
        policy.addContentLengthRangeCondition(MIN_FILE_SIZE, maxFileSize);
        return policy;
    }

    /**
     * Returns a stable public URL routed via APISIX (no 1-hour presigned expiration).
     */
    public String getDownloadUrl(String objectName) {
        if (objectName == null || objectName.isBlank() || objectName.contains("..") || objectName.contains("\\")) {
            throw new BusinessLogicException("Invalid objectName");
        }
        String cleanKey = objectName.startsWith("/") ? objectName.substring(1) : objectName;
        if (cleanKey.isBlank()) {
            throw new BusinessLogicException("Invalid objectName");
        }
        return normalizeBaseUrl(publicBaseUrl) + "/" + bucketName + "/" + cleanKey;
    }

    /**
     * Internal backend-only cleanup for superseded or deleted public assets.
     */
    public void deleteObject(String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            return;
        }
        try {
            minioClient.removeObject(
                    RemoveObjectArgs.builder()
                            .bucket(bucketName)
                            .object(objectKey)
                            .build()
            );
            log.debug("Deleted object from public bucket [{}]: {}", bucketName, objectKey);
        } catch (Exception e) {
            log.warn("Failed to delete object [{}] from public bucket [{}]: {}", objectKey, bucketName, e.getMessage());
        }
    }

    private static String normalizeBaseUrl(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return "";
        }
        String trimmed = baseUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}
