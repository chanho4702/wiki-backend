-- 이관 대형 첨부 업로드 세션 + 첨부·댓글 멱등 원장 (WIKI-2 W2/W3).
--
-- 왜 위키 테이블인가: 첨부의 최종 저장 좌표·완료·DB 등록은 위키만 결정한다(설계 §0 — 엔진은 위키 저장소를
-- 모른다). 엔진은 세션 id와 파트 번호만 안다. 세션 행이 위키에 있어야 엔진이 몇 주 뒤에 재기동해도
-- "어디까지 받았나"를 위키에 물어 이어 보낼 수 있다(GET /uploads/{id}).

CREATE TABLE import_upload_session (
    id                    VARCHAR(36)  PRIMARY KEY,           -- UUID — 엔진에 나가는 불투명 id
    page_id               BIGINT       NOT NULL REFERENCES page (id) ON DELETE CASCADE,
    import_key            VARCHAR(200),
    actor_id              BIGINT       NOT NULL,
    filename              VARCHAR(255) NOT NULL,
    content_type          VARCHAR(100),                       -- 첫 파트에서 바이트로 판정
    size_bytes            BIGINT       NOT NULL CHECK (size_bytes > 0),
    sha256                VARCHAR(64)  NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    part_size             BIGINT       NOT NULL CHECK (part_size > 0),
    part_count            INT          NOT NULL CHECK (part_count BETWEEN 1 AND 10000),
    storage_backend       VARCHAR(16)  NOT NULL CHECK (storage_backend IN ('LOCAL', 'S3')),
    storage_bucket        VARCHAR(255),
    storage_key           VARCHAR(64)  NOT NULL,
    storage_upload_id     VARCHAR(1024) NOT NULL,             -- S3 uploadId는 길다(수백 자)
    -- presigned: 엔진이 저장소 presigned URL로 직접 PUT(바이트가 위키를 지나지 않음, 진행의 정본은 저장소 ListParts)
    -- proxy: 위키가 파트를 받아 중계(진행의 정본은 import_upload_part). presigned 세션도 파트 단위로 proxy 강등할 수 있다.
    upload_mode           VARCHAR(16)  NOT NULL CHECK (upload_mode IN ('presigned', 'proxy')),
    status                VARCHAR(16)  NOT NULL
        CHECK (status IN ('OPEN', 'VERIFYING', 'COMPLETED', 'FAILED', 'ABORTED')),
    defer_indexing        BOOLEAN      NOT NULL DEFAULT FALSE, -- complete 요청의 색인 보류 — 비동기 검증 스레드가 이어받는다
    -- 검증 임차(lease): 여러 위키 노드의 정리 작업이 같은 VERIFYING 세션을 동시에 검증·등록하지 않게(조건부 UPDATE로 획득).
    verify_owner          VARCHAR(36),
    verify_lease_until    TIMESTAMPTZ,
    completed_version     VARCHAR(255),                       -- multipart 확정이 준 객체 버전(버전 관리 버킷) — 정리가 정확히 지운다
    attachment_id         BIGINT,                             -- COMPLETED 결과(FK 없음: 첨부가 지워져도 세션 이력은 남는다)
    outcome               VARCHAR(16),
    failure               VARCHAR(500),
    created_at            TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at            TIMESTAMPTZ  NOT NULL DEFAULT now(),
    expires_at            TIMESTAMPTZ  NOT NULL
);

-- 같은 원본 첨부로 열린 세션은 하나 — 엔진 재시도가 세션을 두 개 열면 같은 파일이 두 번 올라간다.
CREATE UNIQUE INDEX uq_import_upload_session_open_key ON import_upload_session (import_key)
    WHERE import_key IS NOT NULL AND status IN ('OPEN', 'VERIFYING');
-- 정리 작업(만료 OPEN, 멈춘 VERIFYING)이 상태별로 오래된 것부터 집는다.
CREATE INDEX idx_import_upload_session_status_expiry ON import_upload_session (status, expires_at);
CREATE INDEX idx_import_upload_session_page ON import_upload_session (page_id);

CREATE TABLE import_upload_part (
    session_id   VARCHAR(36) NOT NULL REFERENCES import_upload_session (id) ON DELETE CASCADE,
    part_number  INT         NOT NULL CHECK (part_number BETWEEN 1 AND 10000),
    size_bytes   BIGINT      NOT NULL,
    sha256       VARCHAR(64) NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    etag         VARCHAR(255),                                -- S3 UploadPart ETag(로컬은 NULL)
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (session_id, part_number)
);

-- 파트 쓰기 잠금 — 같은 파트를 두 요청이 겹쳐 쓰지 않게(로컬은 바이트가 섞이고, S3는 이긴 ETag와 기록이 어긋난다).
-- 저장소 쓰기 동안 DB 커넥션을 붙들지 않으려고 행 잠금 대신 짧은 트랜잭션으로 토큰을 잡고 기한(until)을 둔다.
CREATE TABLE import_upload_part_lock (
    session_id   VARCHAR(36) NOT NULL REFERENCES import_upload_session (id) ON DELETE CASCADE,
    part_number  INT         NOT NULL,
    token        VARCHAR(36) NOT NULL,
    locked_until TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (session_id, part_number)
);

-- 첨부·댓글의 멱등 원장. 문서는 page.import_key(V38)가 이미 맡는다 — 여기 두 벌로 두지 않는다.
-- 키 형식은 엔진이 정하는 불투명 문자열이다(위키는 해석하지 않는다).
CREATE TABLE import_origin (
    id            BIGSERIAL    PRIMARY KEY,
    kind          VARCHAR(16)  NOT NULL CHECK (kind IN ('ATTACHMENT', 'COMMENT')),
    import_key    VARCHAR(200) NOT NULL,
    target_id     BIGINT       NOT NULL,                      -- FK 없음: 대상이 지워졌다는 사실 자체가 판정 근거다(DELETED)
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_import_origin_kind_key UNIQUE (kind, import_key)
);
-- 대조 리포트(GET /spaces/{id}/imported-attachments)가 첨부 id에서 원장을 찾는다.
CREATE INDEX idx_import_origin_kind_target ON import_origin (kind, target_id);
