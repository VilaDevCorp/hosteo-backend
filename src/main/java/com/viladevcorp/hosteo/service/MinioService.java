package com.viladevcorp.hosteo.service;

import com.viladevcorp.hosteo.exceptions.FileTooBigException;
import com.viladevcorp.hosteo.exceptions.FileTypeNotSupportedException;
import com.viladevcorp.hosteo.model.types.ImageType;
import io.minio.*;
import io.minio.errors.ErrorResponseException;
import io.minio.errors.MinioException;
import io.minio.http.Method;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
public class MinioService {
  private static final long MAX_IMAGE_SIZE_BYTES = 5000000L;
  private static final Set<String> ALLOWED_CONTENT_TYPES = Set.of("image/png", "image/jpeg");
  private static final int URL_EXPIRY_HOURS = 2;
  private static final Duration URL_CACHE_TTL = Duration.ofMinutes(90);
  private static final String IMAGE_CACHE_CONTROL =
      "private, max-age=" + URL_CACHE_TTL.toSeconds();
  private static final int MAX_CACHE_SIZE = 10_000;

  private record CachedUrl(String url, Instant expiresAt) {
    boolean isValid(Instant now) {
      return now.isBefore(expiresAt);
    }
  }

  private final MinioClient minioClient;
  private final Clock clock;
  private final ConcurrentHashMap<String, CachedUrl> urlCache = new ConcurrentHashMap<>();
  private volatile boolean bucketReady = false;

  @Value("${minio.bucket}")
  private String minioBucket;

  @Autowired
  public MinioService(
      @Value("${minio.url}") String minioUrl,
      @Value("${minio.access-key}") String minioAccessKey,
      @Value("${minio.secret-key}") String minioSecretKey) {
    this(
        MinioClient.builder()
            .endpoint(minioUrl)
            .credentials(minioAccessKey, minioSecretKey)
            .build(),
        Clock.systemUTC());
  }

  MinioService(MinioClient minioClient) {
    this(minioClient, Clock.systemUTC());
  }

  MinioService(MinioClient minioClient, Clock clock) {
    this.minioClient = minioClient;
    this.clock = clock;
  }

  @PostConstruct
  void initBucket() {
    try {
      ensureBucketExists();
      log.info("Bucket '{}' is ready", minioBucket);
    } catch (Exception e) {
      log.error("Could not verify or create bucket '{}'", minioBucket, e);
    }
  }

  private void ensureBucketExists() throws Exception {
    if (bucketReady) {
      return;
    }
    if (!minioClient.bucketExists(BucketExistsArgs.builder().bucket(minioBucket).build())) {
      try {
        minioClient.makeBucket(MakeBucketArgs.builder().bucket(minioBucket).build());
      } catch (ErrorResponseException e) {
        String code = e.errorResponse().code();
        if (!"BucketAlreadyOwnedByYou".equals(code) && !"BucketAlreadyExists".equals(code)) {
          throw e;
        }
      }
    }
    bucketReady = true;
  }

  /**
   * Stores the given image for the owner identified by {@code id}. If {@code image} is null or
   * empty, the current image is removed instead.
   */
  public void updateImage(ImageType type, String id, MultipartFile image)
      throws FileTooBigException, FileTypeNotSupportedException, MinioException {
    String objectName = type.objectName(id);
    try {
      ensureBucketExists();
      if (image == null || image.isEmpty()) {
        removeObject(objectName);
        urlCache.remove(objectName);
        return;
      }
      validateImage(image, type);
      minioClient.putObject(
          PutObjectArgs.builder()
              .bucket(minioBucket)
              .object(objectName)
              .contentType(image.getContentType())
              .stream(image.getInputStream(), image.getSize(), -1)
              .build());
      urlCache.remove(objectName);
    } catch (FileTooBigException | FileTypeNotSupportedException e) {
      throw e;
    } catch (Exception e) {
      throw new MinioException("Error uploading " + type.name().toLowerCase() + " image");
    }
  }

  /** Returns a presigned URL without checking whether the object exists. */
  public String getImageUrl(ImageType type, String id) throws MinioException {
    try {
      ensureBucketExists();
      return getOrCreatePresignedUrl(type.objectName(id));
    } catch (Exception e) {
      throw new MinioException("Error getting " + type.name().toLowerCase() + " image");
    }
  }

  /** Returns a presigned URL, or {@code null} when no image is stored for the owner. */
  public String getImageUrlIfExists(ImageType type, String id) throws MinioException {
    try {
      ensureBucketExists();
      String objectName = type.objectName(id);
      try {
        minioClient.statObject(
            StatObjectArgs.builder().bucket(minioBucket).object(objectName).build());
      } catch (Exception e) {
        urlCache.remove(objectName);
        return null;
      }
      return getOrCreatePresignedUrl(objectName);
    } catch (Exception e) {
      throw new MinioException("Error getting " + type.name().toLowerCase() + " image");
    }
  }

  /** Best-effort removal that never fails the caller. */
  public void deleteImage(ImageType type, String id) {
    String objectName = type.objectName(id);
    urlCache.remove(objectName);
    try {
      ensureBucketExists();
      removeObject(objectName);
    } catch (Exception e) {
      log.warn("Could not delete {} image for {}", type, id, e);
    }
  }

  private String getOrCreatePresignedUrl(String objectName) throws Exception {
    Instant now = Instant.now(clock);
    CachedUrl cached = urlCache.get(objectName);
    if (cached != null && cached.isValid(now)) {
      return cached.url();
    }
    String url = createPresignedUrl(objectName);
    if (urlCache.size() >= MAX_CACHE_SIZE) {
      urlCache.entrySet().removeIf(entry -> !entry.getValue().isValid(now));
    }
    urlCache.put(objectName, new CachedUrl(url, now.plus(URL_CACHE_TTL)));
    return url;
  }

  private String createPresignedUrl(String objectName) throws Exception {
    return minioClient.getPresignedObjectUrl(
        GetPresignedObjectUrlArgs.builder()
            .bucket(minioBucket)
            .object(objectName)
            .method(Method.GET)
            .expiry(URL_EXPIRY_HOURS, TimeUnit.HOURS)
            .extraQueryParams(Map.of("response-cache-control", IMAGE_CACHE_CONTROL))
            .build());
  }

  private void removeObject(String objectName) throws Exception {
    minioClient.removeObject(
        RemoveObjectArgs.builder().bucket(minioBucket).object(objectName).build());
  }

  private void validateImage(MultipartFile image, ImageType type)
      throws FileTooBigException, FileTypeNotSupportedException {
    if (image.getSize() > MAX_IMAGE_SIZE_BYTES) {
      throw new FileTooBigException(type.name().toLowerCase() + " image is too big");
    }
    if (image.getContentType() == null
        || !ALLOWED_CONTENT_TYPES.contains(image.getContentType())) {
      throw new FileTypeNotSupportedException(
          type.name().toLowerCase() + " image type not supported");
    }
  }
}
