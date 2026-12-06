package com.platform.wikibackend.attachment;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.ReadableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.UUID;

/** 로컬 디스크 첨부 저장 — 파일명은 UUID(storage_key), 원본명은 DB에만(경로 조작 차단). */
@Component
public class LocalFileStorage implements AttachmentStorage {

    /** 미완료 멀티파트의 스테이징 파일 자리. 같은 볼륨이라 complete가 복사 없이 rename으로 끝난다. */
    static final String UPLOADS_DIR = ".uploads";

    private final Path dir;

    public LocalFileStorage(@Value("${platform.wiki.files-dir}") String filesDir) {
        this.dir = Path.of(filesDir);
    }

    @PostConstruct
    void init() throws IOException {
        Files.createDirectories(dir);
        Files.createDirectories(dir.resolve(UPLOADS_DIR));
    }

    @Override
    public StorageBackend backend() {
        return StorageBackend.LOCAL;
    }

    @Override
    public StoredObject store(InputStream in, long contentLength, String contentType) {
        String key = UUID.randomUUID().toString();
        try {
            Files.copy(in, resolve(key), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            try {
                Files.deleteIfExists(resolve(key));
            } catch (IOException cleanupFailure) {
                e.addSuppressed(cleanupFailure);
            }
            throw new UncheckedIOException("첨부 저장 실패", e);
        }
        return new StoredObject(backend(), null, key, null);
    }

    @Override
    public Resource open(String bucket, String key, String version) {
        return new FileSystemResource(resolve(key));
    }

    @Override
    public InputStream openRange(String bucket, String key, String version, long start, long length) {
        try {
            FileChannel channel = FileChannel.open(resolve(key), StandardOpenOption.READ);
            try {
                channel.position(start);
                return new BoundedInputStream(Channels.newInputStream(channel), length);
            } catch (IOException | RuntimeException e) {
                channel.close();
                throw e;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("첨부 부분 읽기 실패", e);
        }
    }

    /** 실패는 무해(고아 파일) — 호출부가 WARN 로그. */
    @Override
    public boolean delete(String bucket, String key, String version) {
        try {
            return Files.deleteIfExists(resolve(key));
        } catch (IOException e) {
            return false;
        }
    }

    /** 첨부 디렉터리 볼륨의 남은 바이트 — 이관 프리플라이트(storage-info)가 읽는다. 모르면 -1. */
    public long usableBytes() {
        try {
            return Files.getFileStore(dir).getUsableSpace();
        } catch (IOException e) {
            return -1L;
        }
    }

    // ── 멀티파트: 스테이징 파일 하나에 파트를 제자리(offset)에 쓰고, complete에서 rename ──
    // 파트를 따로 파일로 두고 이어 붙이면 complete가 파일 크기만큼 디스크를 한 번 더 읽고 쓴다(20GB면 수 분).
    // 제자리 쓰기는 순서가 뒤섞이거나 같은 파트가 다시 와도 같은 범위를 덮어쓸 뿐이라 결과가 같다.

    @Override
    public MultipartTarget beginMultipart(String contentType) {
        String uploadId = UUID.randomUUID().toString();
        try {
            Files.createDirectories(dir.resolve(UPLOADS_DIR));
            Files.createFile(staging(uploadId));
        } catch (IOException e) {
            throw new UncheckedIOException("첨부 업로드 스테이징 생성 실패", e);
        }
        return new MultipartTarget(backend(), null, UUID.randomUUID().toString(), uploadId);
    }

    @Override
    public String uploadPart(MultipartTarget target, int partNumber, long offset, InputStream input, long length) {
        Path file = staging(target.uploadId());
        if (!Files.exists(file)) {
            throw new MultipartGoneException("업로드 스테이징 파일이 없습니다: " + target.uploadId(), null);
        }
        try (FileChannel out = FileChannel.open(file, StandardOpenOption.WRITE)) {
            ReadableByteChannel in = Channels.newChannel(input);
            long written = 0;
            while (written < length) {
                long n = out.transferFrom(in, offset + written, length - written);
                if (n <= 0) {
                    break; // 입력이 먼저 끝났다 — 길이 대조는 호출부(바이트 수 세기)가 한다
                }
                written += n;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("첨부 파트 저장 실패", e);
        }
        return null;
    }

    @Override
    public StoredObject completeMultipart(MultipartTarget target, List<CompletedPart> parts) {
        try {
            Files.move(staging(target.uploadId()), resolve(target.key()), StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.NoSuchFileException gone) {
            throw new MultipartGoneException("업로드 스테이징 파일이 없습니다(정리됐거나 이미 확정됨)", gone);
        } catch (IOException e) {
            throw new UncheckedIOException("첨부 업로드 확정 실패", e);
        }
        return new StoredObject(backend(), null, target.key(), null);
    }

    @Override
    public void abortMultipart(MultipartTarget target) {
        try {
            Files.deleteIfExists(staging(target.uploadId()));
        } catch (IOException e) {
            throw new UncheckedIOException("첨부 업로드 스테이징 삭제 실패", e);
        }
    }

    /** uploadId는 UUID로만 받는다 — DB 값이지만 파일 경로가 되므로 형식을 한 번 더 고정한다. */
    private Path staging(String uploadId) {
        return resolve(UPLOADS_DIR + "/" + UUID.fromString(uploadId) + ".part");
    }

    private Path resolve(String key) {
        Path resolved = dir.resolve(key).normalize();
        if (!resolved.startsWith(dir.normalize())) {
            throw new IllegalArgumentException("잘못된 첨부 storage key");
        }
        return resolved;
    }
}
