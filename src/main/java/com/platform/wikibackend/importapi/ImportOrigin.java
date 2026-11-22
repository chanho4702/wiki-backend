package com.platform.wikibackend.importapi;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;

import java.time.Instant;

/**
 * 이관 멱등 원장 한 줄 — "이 원본 객체(import key)는 위키의 이 대상으로 들어왔다"(V46).
 *
 * 문서는 page.import_key(V38)가 맡고, 여기는 첨부·댓글이다. 엔진이 응답을 잃고 같은 요청을 다시 보내도
 * 이 행이 있으면 새로 쓰지 않고 기존 대상을 돌려준다(S-42·S-43).
 */
@Entity
@Table(name = "import_origin",
        uniqueConstraints = @UniqueConstraint(name = "uq_import_origin_kind_key", columnNames = {"kind", "import_key"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ImportOrigin {

    public enum Kind { ATTACHMENT, COMMENT }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Kind kind;

    @Column(name = "import_key", nullable = false, length = 200)
    private String importKey;

    @Column(name = "target_id", nullable = false)
    private Long targetId;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    public static ImportOrigin of(Kind kind, String importKey, long targetId) {
        ImportOrigin o = new ImportOrigin();
        o.kind = kind;
        o.importKey = importKey;
        o.targetId = targetId;
        return o;
    }

    /** 첨부가 새 id로 다시 들어온 경우(옛 첨부를 사람이 지웠다) 원장을 새 대상으로 옮긴다. */
    public void retarget(long targetId) {
        this.targetId = targetId;
    }
}
