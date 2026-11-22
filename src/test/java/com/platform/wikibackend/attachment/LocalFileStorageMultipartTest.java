package com.platform.wikibackend.attachment;

import com.platform.wikibackend.support.SyntheticBytes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 로컬 백엔드 멀티파트(WIKI-2 W2) — 스테이징 파일 하나에 파트를 제자리 쓰고 complete에서 rename.
 * 순서가 뒤섞이거나 같은 파트가 다시 와도 결과 파일이 원본과 같아야 한다(재개·재전송의 전제).
 */
class LocalFileStorageMultipartTest {

    private static final long SEED = 7;
    private static final long PART = 1024 * 1024;

    @TempDir
    Path dir;

    @Test
    void 파트를_순서_없이_다시_보내도_완성본은_원본과_같고_스테이징은_남지_않는다() throws Exception {
        LocalFileStorage storage = new LocalFileStorage(dir.toString());
        storage.init();
        long size = 3 * PART + 123;
        MultipartTarget target = storage.beginMultipart("application/octet-stream");

        for (int n : new int[]{3, 1, 4, 2, 1}) { // 1번은 두 번(재전송)
            long offset = (n - 1) * PART;
            long length = n == 4 ? size - 3 * PART : PART;
            try (InputStream in = SyntheticBytes.slice(SEED, offset, length)) {
                assertThat(storage.uploadPart(target, n, offset, in, length)).isNull();
            }
        }
        StoredObject stored = storage.completeMultipart(target, List.of());

        Path file = dir.resolve(stored.key());
        assertThat(Files.size(file)).isEqualTo(size);
        assertThat(sha256(file)).isEqualTo(SyntheticBytes.sha256(SEED, 0, size));
        try (var staged = Files.list(dir.resolve(LocalFileStorage.UPLOADS_DIR))) {
            assertThat(staged).isEmpty();
        }
    }

    @Test
    void 중단하면_스테이징_파일이_지워지고_두_번_불러도_무해하다() throws Exception {
        LocalFileStorage storage = new LocalFileStorage(dir.toString());
        storage.init();
        MultipartTarget target = storage.beginMultipart(null);
        try (InputStream in = SyntheticBytes.slice(SEED, 0, PART)) {
            storage.uploadPart(target, 1, 0, in, PART);
        }

        storage.abortMultipart(target);
        storage.abortMultipart(target);

        try (var staged = Files.list(dir.resolve(LocalFileStorage.UPLOADS_DIR))) {
            assertThat(staged).isEmpty();
        }
        assertThat(storage.usableBytes()).isPositive();
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest d = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) d.update(buf, 0, n);
        }
        return HexFormat.of().formatHex(d.digest());
    }
}
