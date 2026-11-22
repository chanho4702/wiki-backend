-- 이관 이력 자리 수(WIKI-2 W3, S-06).
--
-- 지난 버전을 문서 생성 요청 하나에 전부 실으면 요청이 (k+1)배로 커지고 타임아웃에 걸린다. 그래서 문서를
-- 버전 k+1로 먼저 만들고 리비전 1..k를 POST /pages/{id}/revisions:batch로 나눠 채운다. 청크가 채울 수 있는
-- 범위가 정확히 1..k여야 하므로(그 위 번호는 이관 뒤 사람이 쓴 버전일 수 있다) k를 문서에 남긴다.
-- 기존 행은 0(자리 없음) — 일반 문서·옛 이관 문서는 batch 대상이 아니다.
ALTER TABLE page ADD COLUMN import_history_slots INT NOT NULL DEFAULT 0
    CHECK (import_history_slots >= 0);
