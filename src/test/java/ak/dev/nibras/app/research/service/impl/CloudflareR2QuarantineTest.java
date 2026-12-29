package ak.dev.nibras.app.research.service.impl;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.research.service.S3StorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.io.ByteArrayInputStream;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** The R2 side of the quarantine vault: server-side copy, and a read fallback to quarantine/ for sealed assets. */
class CloudflareR2QuarantineTest {

    S3Client s3;
    CloudflareR2StorageService r2;
    final String key = "media/" + UUID.randomUUID() + "/feed.webp";

    @BeforeEach
    void wire() {
        s3 = mock(S3Client.class);
        r2 = new CloudflareR2StorageService(s3, mock(S3Presigner.class));
        ReflectionTestUtils.setField(r2, "bucketName", "bucket");
    }

    private static ResponseInputStream<GetObjectResponse> body(String text) {
        byte[] b = text.getBytes();
        return new ResponseInputStream<>(GetObjectResponse.builder().contentLength((long) b.length).contentType("image/webp").build(),
                AbortableInputStream.create(new ByteArrayInputStream(b)));
    }

    private static NoSuchKeyException notFound() {
        return (NoSuchKeyException) NoSuchKeyException.builder().statusCode(404).message("nope").build();
    }

    @Test
    void thisBackendAdvertisesObjectMoves() {
        assertTrue(r2.supportsObjectMove());
    }

    @Test
    void copyObjectIsAServerSideCopyWithinTheBucketKeepingMetadata() {
        r2.copyObject(key, "quarantine/" + key);
        ArgumentCaptor<CopyObjectRequest> req = ArgumentCaptor.forClass(CopyObjectRequest.class);
        verify(s3).copyObject(req.capture());
        assertEquals("bucket", req.getValue().sourceBucket());
        assertEquals(key, req.getValue().sourceKey());
        assertEquals("bucket", req.getValue().destinationBucket());
        assertEquals("quarantine/" + key, req.getValue().destinationKey());
        assertEquals("COPY", req.getValue().metadataDirectiveAsString());
    }

    @Test
    void aSealedAssetIsStillReadableByTheServerFromQuarantine() throws Exception {
        when(s3.getObject(any(GetObjectRequest.class))).thenAnswer(inv -> {
            GetObjectRequest r = inv.getArgument(0);
            if (r.key().equals(key)) throw notFound();
            if (r.key().equals("quarantine/" + key)) return body("pixels");
            throw notFound();
        });
        S3StorageService.S3ObjectStream s = r2.getObject(key);
        assertEquals("pixels", new String(s.inputStream().readAllBytes()));
    }

    @Test
    void aGenuinelyMissingObjectIsStillA404() {
        when(s3.getObject(any(GetObjectRequest.class))).thenThrow(notFound());
        AppException e = assertThrows(AppException.class, () -> r2.getObject(key));
        assertEquals(404, e.getStatus().value());
    }

    @Test
    void keysThatCanNeverBeSealedAreNotRetriedUnderQuarantine() {
        when(s3.getObject(any(GetObjectRequest.class))).thenThrow(notFound());
        assertThrows(AppException.class, () -> r2.getObject("posts/media/photo.jpg"));
        assertThrows(AppException.class, () -> r2.getObject("originals/2026/12/" + UUID.randomUUID() + "/source.bin"));
        verify(s3, times(2)).getObject(any(GetObjectRequest.class));            // one attempt each, no quarantine/ probe
    }

    @Test
    void theFallbackDoesNotRecurseOnASealedKey() {
        when(s3.getObject(any(GetObjectRequest.class))).thenThrow(notFound());
        assertThrows(AppException.class, () -> r2.getObject("quarantine/" + key));
        verify(s3, times(1)).getObject(any(GetObjectRequest.class));
    }
}
