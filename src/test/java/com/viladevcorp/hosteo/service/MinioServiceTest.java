package com.viladevcorp.hosteo.service;

import com.viladevcorp.hosteo.exceptions.FileTooBigException;
import com.viladevcorp.hosteo.exceptions.FileTypeNotSupportedException;
import com.viladevcorp.hosteo.model.types.ImageType;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.errors.MinioException;
import io.minio.http.Method;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MinioServiceTest {

  @Mock private MinioClient minioClient;

  private MinioService minioService;

  @BeforeEach
  void setUp() throws Exception {
    minioService = new MinioService(minioClient);
    ReflectionTestUtils.setField(minioService, "minioBucket", "test-bucket");
    lenient().when(minioClient.bucketExists(any())).thenReturn(true);
  }

  @Test
  @DisplayName("Object keys are prefixed by image type")
  void When_BuildObjectName_IncludesTypePrefix() {
    UUID id = UUID.randomUUID();

    assertEquals("profile_" + id, ImageType.PROFILE.objectName(id.toString()));
    assertEquals("apartment_" + id, ImageType.APARTMENT.objectName(id.toString()));
    assertEquals("worker_" + id, ImageType.WORKER.objectName(id.toString()));
  }

  @Test
  @DisplayName("Uploading a valid image stores it")
  void When_UpdateImage_Ok() throws Exception {
    MockMultipartFile image = new MockMultipartFile("image", "a.png", "image/png", new byte[10]);
    String id = UUID.randomUUID().toString();

    minioService.updateImage(ImageType.WORKER, id, image);

    verify(minioClient).putObject(any(PutObjectArgs.class));
  }

  @Test
  @DisplayName("Uploading a null image removes the stored object")
  void When_UpdateImageWithNull_RemovesObject() throws Exception {
    String id = UUID.randomUUID().toString();

    minioService.updateImage(ImageType.APARTMENT, id, null);

    verify(minioClient).removeObject(any(RemoveObjectArgs.class));
    verify(minioClient, never()).putObject(any(PutObjectArgs.class));
  }

  @Test
  @DisplayName("Uploading an image over 5MB is rejected")
  void When_UpdateImageTooBig_ThrowsFileTooBig() {
    MockMultipartFile image =
        new MockMultipartFile("image", "a.png", "image/png", new byte[5_000_001]);

    assertThrows(
        FileTooBigException.class,
        () -> minioService.updateImage(ImageType.PROFILE, "user", image));
  }

  @Test
  @DisplayName("Uploading a non image file is rejected")
  void When_UpdateImageWithUnsupportedType_Throws() {
    MockMultipartFile image = new MockMultipartFile("image", "a.gif", "image/gif", new byte[10]);

    assertThrows(
        FileTypeNotSupportedException.class,
        () -> minioService.updateImage(ImageType.PROFILE, "user", image));
  }

  @Test
  @DisplayName("Getting an image url signs the type key")
  void When_GetImageUrl_ReturnsPresignedUrl() throws Exception {
    String id = UUID.randomUUID().toString();
    when(minioClient.getPresignedObjectUrl(any())).thenReturn("http://minio/signed");

    String url = minioService.getImageUrl(ImageType.APARTMENT, id);

    assertEquals("http://minio/signed", url);
    ArgumentCaptor<GetPresignedObjectUrlArgs> captor =
        ArgumentCaptor.forClass(GetPresignedObjectUrlArgs.class);
    verify(minioClient).getPresignedObjectUrl(captor.capture());
    assertEquals("apartment_" + id, captor.getValue().object());
    assertEquals(Method.GET, captor.getValue().method());
    assertTrue(
        captor
            .getValue()
            .extraQueryParams()
            .get("response-cache-control")
            .contains("private, max-age=5400"));
  }

  @Test
  @DisplayName("Repeated image url lookups reuse the cached presigned url")
  void When_GetImageUrlRepeated_ReusesCachedUrl() throws Exception {
    String id = UUID.randomUUID().toString();
    when(minioClient.getPresignedObjectUrl(any())).thenReturn("http://minio/signed-1");

    String first = minioService.getImageUrl(ImageType.APARTMENT, id);
    String second = minioService.getImageUrl(ImageType.APARTMENT, id);

    assertEquals("http://minio/signed-1", first);
    assertEquals("http://minio/signed-1", second);
    verify(minioClient, times(1)).getPresignedObjectUrl(any());
  }

  @Test
  @DisplayName("Cached presigned url refreshes after TTL expires")
  void When_CachedUrlExpires_GeneratesNewUrl() throws Exception {
    Instant base = Instant.parse("2026-01-01T10:00:00Z");
    Instant[] currentTime = {base};
    Clock mutableClock =
        new Clock() {
          @Override
          public ZoneOffset getZone() {
            return ZoneOffset.UTC;
          }

          @Override
          public Clock withZone(java.time.ZoneId zone) {
            return this;
          }

          @Override
          public Instant instant() {
            return currentTime[0];
          }
        };
    MinioService serviceWithClock = new MinioService(minioClient, mutableClock);
    ReflectionTestUtils.setField(serviceWithClock, "minioBucket", "test-bucket");

    String id = UUID.randomUUID().toString();
    when(minioClient.getPresignedObjectUrl(any()))
        .thenReturn("http://minio/signed-1", "http://minio/signed-2");

    assertEquals("http://minio/signed-1", serviceWithClock.getImageUrl(ImageType.APARTMENT, id));

    currentTime[0] = base.plus(Duration.ofMinutes(89));
    assertEquals("http://minio/signed-1", serviceWithClock.getImageUrl(ImageType.APARTMENT, id));

    currentTime[0] = base.plus(Duration.ofMinutes(90));
    assertEquals("http://minio/signed-2", serviceWithClock.getImageUrl(ImageType.APARTMENT, id));
    verify(minioClient, times(2)).getPresignedObjectUrl(any());
  }

  @Test
  @DisplayName("Updating or deleting an image invalidates the cached presigned url")
  void When_UpdateOrDeleteImage_EvictsCachedUrl() throws Exception {
    String id = UUID.randomUUID().toString();
    MockMultipartFile image = new MockMultipartFile("image", "a.png", "image/png", new byte[10]);
    when(minioClient.getPresignedObjectUrl(any()))
        .thenReturn("http://minio/signed-1", "http://minio/signed-2", "http://minio/signed-3");

    assertEquals("http://minio/signed-1", minioService.getImageUrl(ImageType.APARTMENT, id));

    minioService.updateImage(ImageType.APARTMENT, id, image);
    assertEquals("http://minio/signed-2", minioService.getImageUrl(ImageType.APARTMENT, id));

    minioService.deleteImage(ImageType.APARTMENT, id);
    assertEquals("http://minio/signed-3", minioService.getImageUrl(ImageType.APARTMENT, id));

    verify(minioClient, times(3)).getPresignedObjectUrl(any());
  }

  @Test
  @DisplayName("Getting an url for a missing image returns null")
  void When_GetImageUrlIfExistsNotStored_ReturnsNull() throws Exception {
    when(minioClient.statObject(any())).thenThrow(new IOException("not found"));

    assertNull(minioService.getImageUrlIfExists(ImageType.WORKER, UUID.randomUUID().toString()));
  }

  @Test
  @DisplayName("Getting an url for an existing image returns it")
  void When_GetImageUrlIfExistsStored_ReturnsUrl() throws Exception {
    when(minioClient.statObject(any())).thenReturn(null);
    when(minioClient.getPresignedObjectUrl(any())).thenReturn("http://minio/signed");

    String url = minioService.getImageUrlIfExists(ImageType.PROFILE, "john");

    assertEquals("http://minio/signed", url);
  }

  @Test
  @DisplayName("Presigning failures surface as MinioException")
  void When_GetImageUrlFails_ThrowsMinioException() throws Exception {
    when(minioClient.getPresignedObjectUrl(any())).thenThrow(new IOException("boom"));

    MinioException exception =
        assertThrows(
            MinioException.class, () -> minioService.getImageUrl(ImageType.PROFILE, "john"));

    assertTrue(exception.getMessage().contains("profile"));
  }
}
