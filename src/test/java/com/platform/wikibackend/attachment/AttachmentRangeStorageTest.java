package com.platform.wikibackend.attachment;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 부분 읽기(HTTP Range) — 저장소마다 요청한 구간만 스트림으로 연다. */
class AttachmentRangeStorageTest {

    @Test
    void 로컬은_파일_위치를_옮겨_요청한_구간만_읽는다(@TempDir Path dir) throws Exception {
        LocalFileStorage storage = new LocalFileStorage(dir.toString());
        storage.init();
        byte[] bytes = new byte[1000];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) (i * 7);
        StoredObject stored = storage.store(new ByteArrayInputStream(bytes), bytes.length, "video/mp4");

        try (InputStream in = storage.openRange(null, stored.key(), null, 100, 50)) {
            assertThat(in.readAllBytes()).containsExactly(java.util.Arrays.copyOfRange(bytes, 100, 150));
        }
        try (InputStream in = storage.openRange(null, stored.key(), null, 990, 10)) {
            assertThat(in.readAllBytes()).containsExactly(java.util.Arrays.copyOfRange(bytes, 990, 1000));
        }
        try (InputStream in = storage.openRange(null, stored.key(), null, 0, bytes.length)) {
            assertThat(in.readAllBytes()).containsExactly(bytes);
        }
    }

    @Test
    void S3는_GetObject_Range로_위임하고_버전을_유지한다() throws Exception {
        S3Client client = mock(S3Client.class);
        ResponseInputStream<GetObjectResponse> stream = new ResponseInputStream<>(
                GetObjectResponse.builder().contentLength(5L).build(),
                AbortableInputStream.create(new ByteArrayInputStream(new byte[]{1, 2, 3, 4, 5})));
        when(client.getObject(any(GetObjectRequest.class))).thenReturn(stream);
        S3AttachmentStorage storage = new S3AttachmentStorage(client, "wiki-test");

        try (InputStream in = storage.openRange("wiki-old", "object-key", "v-7", 10, 5)) {
            assertThat(in.readAllBytes()).containsExactly(1, 2, 3, 4, 5);
        }

        ArgumentCaptor<GetObjectRequest> get = ArgumentCaptor.forClass(GetObjectRequest.class);
        verify(client).getObject(get.capture());
        assertThat(get.getValue().range()).isEqualTo("bytes=10-14");
        assertThat(get.getValue().bucket()).isEqualTo("wiki-old");
        assertThat(get.getValue().versionId()).isEqualTo("v-7");
    }
}
