<div align="center">

<picture><source media="(prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/chanho4702/chanho4702/main/assets/brand/workpage-wordmark-dark.svg"><img src="https://raw.githubusercontent.com/chanho4702/chanho4702/main/assets/brand/workpage-wordmark-light.svg" alt="WorkPage" height="56"></picture>

**팀 문서·위키 — 스페이스·페이지·버전 이력·첨부의 정본 서비스**

<a href="https://github.com/chanho4702"><img src="https://img.shields.io/badge/part_of-Work-8FAEFF?style=flat-square&labelColor=121826" alt="part of Work"></a>
<img src="https://img.shields.io/badge/WorkPage-backend-4F63D8?style=flat-square&labelColor=121826" alt="WorkPage backend">

</div>

---

# wiki-backend

[![CI](https://github.com/chanho4702/wiki-backend/actions/workflows/ci.yml/badge.svg)](https://github.com/chanho4702/wiki-backend/actions/workflows/ci.yml)
![Java](https://img.shields.io/badge/Java-24-ED8B00?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.0.6-6DB33F?logo=springboot&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-wikidb-4169E1?logo=postgresql&logoColor=white)
![Redis Streams](https://img.shields.io/badge/Redis-Streams-DC382D?logo=redis&logoColor=white)

MSA_TEMPLATE의 **위키 정본 서비스**다. 스페이스와 계층형 페이지, 버전 이력, 첨부 파일을
관리한다. org-service에서 `SPACE` 권한을 확인하고, 변경 이벤트를 Redis Streams에 발행한다.
search-service는 내부 gRPC로 페이지·첨부 메타데이터를 가져가 검색 색인을 만든다.

전체 플랫폼 구성은 [infra-settings](https://github.com/chanho4702/infra-settings), 프론트 기능은
[wiki-front](https://github.com/chanho4702/WIKI)를 참고한다.

## 한눈에 보기

| 항목 | 내용 |
|---|---|
| 런타임 | Java 24 · Spring Boot 4.0.6 · Gradle |
| REST | `:9110` / dev `:19110` · `/api/wiki/**` |
| 내부 gRPC | `:9111` · `WikiContentService` |
| 데이터 | PostgreSQL `wikidb` · Flyway · S3 호환 첨부 저장소(LOCAL 레거시 읽기 지원) |
| 인증·인가 | auth-server RS256 JWT 검증 + org-service `SPACE` grant |
| 이벤트 | Redis Streams `platform:events:v1` |

> dev 프로필에서도 gRPC는 `:9111`을 사용한다. REST만 운영 포트 +10000 규약에 따라
> `:19110`으로 이동한다.

## 빠른 시작

JDK 24와 GitHub Packages의 `common-proto`·`common-starter`(버전은 `build.gradle`이 정본, 현재 0.16.0)를 읽을 토큰이 필요하다.

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-24'
$env:GITHUB_TOKEN = (gh auth token)

.\gradlew.bat test
.\gradlew.bat bootJar
.\gradlew.bat bootRun   # REST :9110, gRPC :9111
```

실행에는 PostgreSQL `wikidb`, Redis, auth-server JWKS, org-service gRPC가 필요하다.

```powershell
docker compose -f ..\infra\keycloak\docker-compose.yml up -d postgres redis keycloak auth-server org-service
```

dev 오프셋 프로필은 `--args='--spring.profiles.active=dev'`를 붙인다. PostgreSQL과 Redis는
dev 설정을 사용하고, auth-server JWKS와 org-service gRPC도 각각 `:19000`, `:19131`로 바뀐다.

## API

모든 REST 엔드포인트는 Bearer JWT가 필요하며, 외부에서는 gateway-server를 통해 접근한다.

| 영역 | 메서드와 경로 | 권한 |
|---|---|---|
| 스페이스 | `GET/POST /api/wiki/spaces` | 목록은 접근 범위, 생성은 인증 |
| 스페이스 | `GET/PUT/DELETE /api/wiki/spaces/{id}` | VIEW / ADMIN / ADMIN |
| 페이지 | `POST /api/wiki/pages` | EDIT |
| 페이지 | `GET /api/wiki/pages/{id}` | VIEW |
| 페이지 트리(지연) | `GET /api/wiki/spaces/{spaceId}/pages/children·recent·search·lookup·by-ids`, `GET /api/wiki/pages/{id}/ancestors·descendants`, `GET /api/wiki/pages/paths` | VIEW |
| 블로그 | `GET /api/wiki/spaces/{spaceId}/blog[?before=&limit=]` | VIEW |
| 복사 | `POST /api/wiki/pages/{id}/copy` `{includeDescendants?, includeRestrictions?, targetSpaceId?, targetParentId?}` | 원본 EDIT + 대상 스페이스 EDIT |
| 알림 | `GET /api/wiki/notifications[?before=&limit=&type=]` → `{unreadCount, items, nextBefore}` | 본인 |
| 내 초안 | `GET /api/wiki/drafts[?limit=]` → `[{page, spaceId, spaceName}]` | 본인 |
| 구독 목록 | `GET /api/wiki/watches`, `POST /api/wiki/watches/unwatch` | 본인 |
| 페이지 | `PUT/DELETE /api/wiki/pages/{id}` | EDIT |
| 공동 초안 확정 | `PUT /api/wiki/pages/{id}/collaboration-draft` | EDIT |
| 게시 | `POST /api/wiki/pages/{id}/publish` | EDIT |
| 버전 | `GET /api/wiki/pages/{pageId}/revisions[/{version}]` | VIEW |
| 복원 | `POST /api/wiki/pages/{pageId}/revisions/{version}/restore` | EDIT |
| 첨부 | `POST/GET /api/wiki/pages/{pageId}/attachments` | EDIT / VIEW |
| 첨부 확정 | `POST /api/wiki/pages/{pageId}/attachments/confirm` | EDIT |
| 첨부 | `GET /api/wiki/attachments/{id}[/inline]`, `DELETE /api/wiki/attachments/{id}` | VIEW / EDIT |
| 공동 편집 ticket | `POST /api/wiki/pages/{pageId}/collaboration-ticket` | EDIT |
| 댓글 | `GET/POST /api/wiki/pages/{pageId}/comments` | VIEW |
| 댓글 | `PUT/DELETE /api/wiki/comments/{id}` | 작성자 (삭제는 스페이스 ADMIN도) |
| 감사 로그 | `GET /api/wiki/spaces/{spaceId}/audit` | 스페이스 ADMIN |
| 감사 로그 | `GET /api/wiki/audit`, `GET /api/wiki/audit/space-deletions` | 전역 관리자 |
| 첨부 고아 리포트 | `GET /api/wiki/admin/attachments/orphans?limit=&maxObjects=` — S3 버킷↔첨부 행 대조 드라이런(삭제 없음, S3 꺼지면 409) | 전역 관리자 |

표는 요약이다. 전체 목록은 `/v3/api-docs`(아래 OpenAPI)가 정본이다.

**초안 노출(2026-10-18)**: `status=draft` 문서는 작성자·그 스페이스 ADMIN·전역 ADMIN만 본다.
조회·트리·검색·알림·라벨 집계·블로그·별표/최근 방문·작업·gRPC `FilterVisiblePages`가 모두
`EffectivePermissionService` 한 곳의 판정을 탄다(초안 아래 하위 문서도 함께 가려진다). 남의 초안 단건 조회는 403.

**보관 문서는 읽기 전용**: 버전을 올리거나 메타를 바꾸는 모든 경로가 `PageWriteGuard`로 409를 낸다.

페이지 수정은 기존 행을 덮는 동시에 전체 스냅샷 revision을 남긴다. 요청의
`expectedVersion`이 현재 버전과 다르면 `409 Conflict`를 반환하며, 과거 버전 복원도 새 버전으로
기록해 이력을 보존한다. 부모 변경 시 자기 자손 아래로 이동하는 순환도 거부한다.
복원은 선택 본문 `{"changeNote": "..."}`를 받는다 — 비우거나 아예 보내지 않으면 서버가
`"v{n} 버전으로 복원"`을 남긴다. 사람이 적었으면 그것이 이긴다(왜 되돌렸는지는 서버가 모른다).

공동 초안 확정은 `expectedPageVersion`과 `expectedGeneration`을 모두 검사한다. page와
`collaboration_document` metadata를 같은 PostgreSQL transaction에서 row lock한 뒤 page revision과
generation을 함께 한 단계 전진시키므로, 동시 저장 중 하나만 성공하고 이전 세션의 늦은 요청은
`409 Conflict`로 끝난다. Yjs binary state 자체는 계속 collaboration-service만 읽고 쓴다.

게시가 아닌 경로(일반 저장·복원·재이관·링크 정리 pass·작업 체크 토글)가 버전을 올리면 같은 transaction에서
공동 초안을 **제자리 리셋**한다(V40): page → draft 순서로 잠근 뒤 `base_page_version`=새 버전,
`generation`+1, `reset_epoch`+1, `reset_pending=true`, state=빈 Y.Doc update. `reset_epoch`는 리셋에서만
오르는 카운터로 collaboration-service store 가드가 본다(`generation`은 게시에서도 오르므로 가드로 쓰지 않는다). 행을 지우지 않는 이유는 collaboration-service가
메모리의 옛 Y.Doc을 다음 저장에서 되살리기 때문이다. 커밋 후 Redis pub/sub `wiki:collaboration:reset`에
`{"room":"page:<id>","resetEpoch":<n>}`을 발행해 열린 세션을 즉시 끊게 한다(실패는 WARN 비차단 —
정확성은 collaboration-service의 세대 가드가 보장한다). 이 리셋은 Yjs state를 건드리는 유일한 예외 경계다.

댓글은 1단 답글까지 허용한다(답글의 답글은 400). 읽기·쓰기 모두 스페이스 VIEW 기준이며 —
org-service에 COMMENT action이 생기기 전까지의 기준선 — 수정은 작성자만, 삭제는 작성자 또는
스페이스 ADMIN(moderation)이 한다. 최상위 댓글을 지우면 답글도 함께 사라진다. `authorName`은
작성 시점 표시 이름 스냅샷이고, `updatedAt`은 본문이 실제로 수정된 시각이라 수정 전에는 null이다
(무변경 재저장은 "(수정됨)"을 남기지 않는다). `anchor_type`은 후속 인라인 댓글 확장 자리다.

### 전역 감사 피드 (`GET /api/wiki/audit`)

플랫폼 관리자 대시보드의 "최근 활동"이 읽는다. 스페이스 스코프 조회와 판정 기준이 다르다 —
org `CheckPermission(GLOBAL, ADMIN)`(`GlobalAdminGuard`)이며, 스페이스 삭제 기록·관리자 현황과 같은
기준이다. 전 스페이스를 가로지르는 목록에는 제한된 문서의 제목이 그대로 들어 있어 스페이스 하나의
ADMIN에게 열 수 없다. 거부는 공통 계약 `{"error": …}`의 403(계정이 승인 대기·정지·비활성이면 그
사실을 문구로 말한다), org-service가 불능이면 503이다 — 권한 없음으로 오인하지 않는다.

쿼리 파라미터는 넷 다 선택이다.

| 파라미터 | 기본 | 뜻 |
|---|---|---|
| `page` | 0 | 0부터 세는 페이지 번호. 음수는 0으로 본다 |
| `size` | 20 | 페이지 크기. 상한 100 — 넘겨도 거절하지 않고 자르며, 응답의 `size`가 실제 적용값이다 |
| `type` | 없음 | `eventType` 필터. 모르는 값은 400(오타를 "기록 없음"으로 돌려주지 않는다) |
| `since` | 없음 | 이 시각 이후만. ISO-8601(`2026-09-01T00:00:00Z`) |

```json
{
  "items": [
    {
      "id": 123, "eventType": "PAGE_TRASHED", "actorId": 7,
      "spaceId": 3, "spaceKey": "DOCS", "pageId": 55,
      "targetTitle": "설계 문서", "summary": "페이지 휴지통 이동",
      "occurredAt": "2026-09-12T01:02:03Z"
    }
  ],
  "page": 0, "size": 20, "total": 1234
}
```

`occurredAt` 내림차순이고, 같은 시각은 id 내림차순으로 갈린다. 필드 이름은 프론트 어댑터와 맞춘
계약이라 엔티티 컬럼명과 다르다: `eventType`=`action`, `targetTitle`=`target_label`,
`occurredAt`=`created_at`. `pageId`는 페이지 대상 기록에만 있고(그 외 null), `spaceKey`는 이미 지워진
스페이스면 null이다 — 감사 기록은 스페이스보다 오래 산다(V30). `summary`는 조작의 한국어 라벨이고
상세가 있으면 `라벨 — 상세`로 붙는다. 라벨의 정본은 `AuditAction` enum 하나다.

`eventType` 값은 `AuditAction`의 값 집합이다: `PAGE_TRASHED`, `PAGE_RESTORED`, `PAGE_PURGED`,
`PAGE_ARCHIVED`, `PAGE_UNARCHIVED`, `PAGE_RESTRICTIONS_CHANGED`, `PAGE_OWNER_CHANGED`,
`PAGE_VERIFIED`, `PAGE_UNVERIFIED`, `ATTACHMENT_DELETED`, `SPACE_UPDATED`, `SPACE_DELETED`,
`TEMPLATE_CREATED`, `TEMPLATE_UPDATED`, `TEMPLATE_DELETED`, `IMPORTED`. **본문 수정은 없다** —
리비전이 이미 남기므로 감사 로그에 넣지 않는다.

정렬을 받치는 인덱스는 V39가 만든다(`created_at DESC, id DESC`와 `action, created_at DESC, id DESC`).
기존 인덱스는 스페이스 스코프용 하나뿐이라 전역 최신순에는 쓰이지 않았다.

### OpenAPI

springdoc이 컨트롤러 주석에서 OpenAPI 3 스펙을 만들어 `GET /v3/api-docs`(JSON)로 낸다. UI는
붙이지 않는다. 게이트웨이도 nginx도 `/v3`를 라우팅하지 않으므로 **클러스터 안에서만** 보이고,
공개 문서 인스턴스(`docs` 프로필)에서는 경로째로 막혀 스펙이 나가지 않는다.

```bash
docker run --rm --network <compose 네트워크> curlimages/curl -s http://wiki-backend:9110/v3/api-docs
```

주석 규약은 컨트롤러마다 `@Tag(영문 리소스명, 한국어 설명)`, 엔드포인트마다
`@Operation(summary)`, 뜻이 드러나지 않는 파라미터에 `@Parameter(description)`, DTO 핵심 필드에
`@Schema(description, example)`다.

공통 오류는 `OpenApiConfig`가 자동으로 붙인다(전부 스키마 `PlatformError`). 이 규칙은
alm-backend·org-service와 맞춘 플랫폼 공통 규칙이라 여기만 바꾸지 않는다.

| 코드 | 붙는 곳 |
|---|---|
| 401·403 | 모든 오퍼레이션 |
| 400 | 요청 본문(`@RequestBody` 또는 `MultipartFile`)이 있는 오퍼레이션 |
| 404 | 경로 변수로 대상을 지목하는 오퍼레이션 |
| 409 | `expectedVersion`을 받는 PUT |
| 503 | 모든 오퍼레이션 — 읽기·쓰기가 모두 org-service 권한 판정을 탄다 |

설명 문구 6종은 wiki·alm·org가 같은 문자열을 쓴다(`OpenApiConfig.ERROR_DESCRIPTIONS`).
400은 요청 본문을 받는 엔드포인트를 기준으로 붙인다 — 400이 날 수 있는 모든 경로의
완전한 목록은 아니다(쿼리 파라미터 형변환 실패 등은 이 표에 없다).

`/internal/**`은 `springdoc.paths-to-exclude`로 스캔에서 통째로 뺀다. 내부 전용 컨트롤러를
새로 만들어도 공개 문서로 새지 않으므로, 거기에는 `@Tag`·`@Operation`을 달 필요가 없다.
`OpenApiDocsTest`가 태그·요약 누락, 내부 경로 노출, 인증 주체 누출, 성공 응답 소실,
그리고 위 400·503 규칙을 회귀로 막는다.

사람이 읽는 문서 페이지는 이 스펙에서 생성한다 — myFront의 `scripts/api`가 스펙을 긁어
`docs/api-reference/`를 만들고 문서 위키로 동기화한다. 생성물을 직접 고치지 말고 여기 주석을 고친다.

### 내부 이관 API (`/internal/wiki/import`, W29 X1)

이관 엔진(migration-service)이 "원본 그대로" 문서를 넣기 위한 **내부 전용** 표면이다. 공개
`/api/wiki/**`로는 할 수 없는 일 — 원본 생성·수정 시각 보존, 지난 버전을 리비전 1..k로 깔기,
미대조 작성자 표시, 버전을 올리지 않는 본문 교체, 알림 없는 댓글·제한 — 을 한다.

- **노출 안 함**: 게이트웨이도 nginx도 `/internal/**`을 라우팅하지 않는다. 브라우저에서는 없는
  경로다. OpenAPI 스펙에서도 빠진다(`springdoc.paths-to-exclude`).
- **인증**: `X-Internal-Token`(= `WIKI_INTERNAL_TOKEN`) 공유 비밀. **비어 있으면 전부 403**이라
  이관을 쓰지 않는 인스턴스는 자동으로 닫혀 있다. 사용자 JWT를 쓰지 않는다.
- **주체**: `X-Actor-Id`(잡 요청자 id). 감사 기록과 `createdBy` 폴백에 쓰인다. 쓰기 요청에서
  없거나 숫자가 아니면 400.
- **권한 검사 없음**: 대상 스페이스 ADMIN 판정은 엔진이 org-service로 이미 끝냈다고 본다.
- **부수효과**: 검색 색인 이벤트(`pageCreated`/`pageUpdated`)만 발행한다. 알림·자동 구독은 없고,
  감사는 문서 한 건당 `IMPORTED` 한 줄만 남는다.

| 메서드 | 경로 | 본문 → 응답 |
|---|---|---|
| POST | `/pages` | `{spaceId, parentId?, importKey?, type, title, content, createdAt, updatedAt, authorId?, importedAuthorName?, sourceUrl?, sortOrder?, labels[], revisions?}` → `{pageId, version, outcome, issues[]}` |
| PUT | `/pages/{id}` | `{title, content, updatedAt, editorId?, editorName, changeNote, sourceUrl?, labels[]}` → `{pageId, version, outcome, issues[]}` |
| PUT | `/pages/{id}/content` | `{content, bumpVersion, changeNote?}` → `{pageId, version, changed}` |
| PUT | `/pages/{id}/order` | `{sortOrder}` → `{pageId, sortOrder, changed}` |
| POST | `/pages/{id}/attachments` | multipart `file` + `filename`·`contentType`·`checksum`·`sourceVersion` → `{attachmentId, inlineUrl, downloadUrl, outcome}` |
| POST | `/pages/{id}/comments` | `{parentCommentId?, authorId?, authorName, body, createdAt}` → `{commentId}` |
| GET | `/comments/{id}` | → `{commentId, pageId, parentCommentId, createdAt}` (없으면 404) |
| PUT | `/pages/{id}/restrictions` | `{view:[{type,id}], edit:[...]}` → 204 |
| GET | `/pages/{id}` | → `{pageId, spaceId, parentId, title, type, contentLength, version, sortOrder, importKey, labels[], attachments[{id,filename,checksum}], commentCount}` |
| GET | `/spaces/{id}/pages?title=` | → `{pages:[{pageId, title, type}]}` (중복이면 여러 건) |
| GET | `/spaces/{id}` | → `{spaceId, key, name}` |
| PUT | `/pages/{id}/attachments/raw` | 본문 = 바이트(≤`WIKI_IMPORT_RAW_MAX_BYTES`), `X-Content-Sha256`·`X-Filename`(RFC 5987)·`X-Import-Key` → `{attachmentId, inlineUrl, downloadUrl, outcome, sizeBytes, sha256}` |
| POST·GET·PUT·POST·DELETE | `/uploads`, `/uploads/{id}`, `/uploads/{id}/parts/{n}`(+`/parts?numbers=`), `/uploads/{id}/complete` | 대형 첨부 업로드 세션. S3면 presigned 파트 URL(기본, 프로브 실패 시 proxy), 그 외 proxy. proxy 파트는 `X-Part-Sha256`, complete는 200 `COMPLETED` 또는 202 `VERIFYING`(폴링) |
| POST | `/pages/{id}/revisions:batch` | `{revisions:[{position,…}]}` → `{pageId, results[{position, outcome}]}` — `POST /pages`의 `historySlots`가 예약한 자리 |
| POST | `/pages/{id}/comments:batch` | `{comments:[{importKey, parentImportKey?, …}]}` → `{pageId, results[{importKey, commentId, outcome}]}` |
| POST | `/pages:exists` | `{ids[], importKeys[]}`(각 ≤500) → `{existing[], byImportKey{}}` |
| GET | `/pages/{id}/attachments?after=&limit=` | → `{attachments[{id,filename,checksum,sizeBytes,contentType}], nextAfter}` |
| POST | `/spaces` | `{key, name, description?}` → `{spaceId, key, name, outcome, adminGranted}` (키 멱등) |
| GET | `/spaces/{id}/stats` | → 문서·첨부(수·바이트)·댓글·리비전·열린 업로드 세션 수 |
| POST | `/spaces/{id}/reindex` | → 202 — 색인 보류 잡의 마감 재색인 |
| POST | `/pages/{id}/trash` | `{expectedImportKey?, cascade?}` → `{pageId, outcome(TRASHED/ALREADY_TRASHED), trashedIds[], promotedIds[]}` — 이관 문서만, 휴지통(복구 가능) |
| GET | `/spaces/{id}/imported-pages?after=&limit=` | → 살아 있는 이관 문서 키셋 `{pages[{pageId, importKey, parentId, title, type, version, updatedAt}], nextAfter}` |
| GET | `/spaces/{id}/imported-attachments?after=&limit=` | → 원장 키가 있는 확정 첨부 키셋 `{attachments[{attachmentId, pageId, importKey, filename, sizeBytes, sha256}], nextAfter}` |
| GET | `/storage-info` | → 저장소 종류·에뮬레이터 여부·이관 한도(좌표 없음) |

WIKI-2(2TB+ 이관) 확장의 세부 계약(헤더·상태 코드·멱등 규칙)은 위키 '개발' 스페이스의 WIKI-2 계약 문서가 정본이다.
요점: `X-Import-Key`(첨부·댓글 멱등, `import_origin`), `X-Import-Defer-Indexing: true`(그 요청의 문서·첨부 색인 이벤트 보류),
벌크헤드(`WIKI_IMPORT_MAX_CONCURRENT` 초과 시 즉시 429 + `Retry-After`), 422 = 지문·길이 불일치(재전송 가능), 413 = 상한 초과.

규칙 몇 가지가 계약의 일부다.

- `authorId`(댓글은 `authorId`, 재이관은 `editorId`)가 있으면 그 사람이 쓴 것이 되고, 없으면
  `X-Actor-Id`가 작성자로 눕고 원본 이름이 표시 스냅샷으로 남는다.
- `importKey`는 멱등 키다(선택). 같은 키의 **살아 있는** 문서가 이미 있으면 아무것도 쓰지 않고
  그 문서를 돌려준다(`outcome: "EXISTING"`). 새로 만들면 `CREATED`, 재이관은 `UPDATED`다.
  형식은 엔진이 정하고 위키는 해석하지 않는다(예: `confluence-dc:{instanceId}:{objectId}`).
  방어는 두 겹이다: 사전 조회와, 그 사이를 파고드는 경합을 막는 부분 유니크 인덱스(V38).
  유니크 위반은 오류로 올리지 않고 다시 찾아 `EXISTING`으로 수렴시킨다 — 오류로 올리면 엔진이
  "실패"로 보고 이미 들어간 문서를 또 넣으려 든다. 휴지통으로 간 문서의 키는 풀려, 버린 문서를
  다시 이관하면 새로 만들어진다.
- `revisions`가 오면 리비전 1..k를 깔고 현재본이 k+1이 된다. 요청의 `version`은 **순서를 정할
  때만** 쓰이고 실제 번호는 서버가 1부터 다시 매긴다.
- `bumpVersion=false`는 버전을 올리지 않고 현재 리비전 본문까지 함께 눌러 이력과 현재를
  일치시킨다(첨부 URL fixup). `true`는 `changeNote`를 단 새 리비전을 만든다(링크 정리).
- 첨부 `outcome`은 같은 이름·같은 checksum이면 `UNCHANGED`(저장소에 쓰지 않는다), 같은
  이름·다른 내용이면 `NEW_VERSION`(같은 id로 갈아끼움), 그 외 `CREATED`다. `X-Import-Key`가 있으면
  이름보다 그 키의 원장(`import_origin`)이 먼저다. multipart는 `checksum`을 보내면 서버가 실제 바이트와
  대조해 다르면 400이다(raw·세션은 422). multipart 상한은 일반 업로드와 같다(`WIKI_MAX_ATTACHMENT_MB`) —
  큰 첨부는 raw·업로드 세션을 쓴다.
- 오류는 플랫폼 계약 `{"error": "메시지"}`, 상태 코드는 400/403/404 그대로다.

요청·응답 예시는 `src/test/resources/fixtures/import-api/*.json`에 있고
`WikiImportApiTest`가 그 파일을 실제 요청 본문으로 쓴다 — migration-service는 같은 픽스처로
가짜 위키 서버를 만든다. 픽스처의 `-1`은 "호출자가 실제 id로 채운다"는 자리 표시다.

## 서비스 경계

```text
gateway-server ──REST/JWT──▶ wiki-backend ──JPA──▶ PostgreSQL
                    (N개)          │                └─ 첨부 메타데이터
                                   ├─S3 API───────▶ 공유 오브젝트 저장소
                                   ├─gRPC─────────▶ org-service (SPACE 권한)
                                   ├─XADD─────────▶ Redis Streams
                                   └◀─gRPC──────── search-service (색인 원문 조달)
```

- 권한은 `VIEW < EDIT < ADMIN`이다. org-service 장애 시 fail-closed하며, 권한 없음과
  서비스 불능을 구분한다.
- 이벤트는 정본 트랜잭션 커밋 이후 발행하고 본문을 싣지 않는다. Redis 발행 실패가 정본을
  롤백하지는 않으며 검색 색인은 재색인으로 복구한다.
- gRPC `WikiContentService`는 search-service 전용이고 컨테이너 외부에 공개하지 않는다. 인증이 없으므로
  `SEARCH_MODE=lite`(search-service 없음)면 아예 뜨지 않는다. 바인드 주소는 `WIKI_GRPC_BIND_ADDRESS`.
- 첨부 파일은 UUID storage key로 공유 S3에 저장하고 DB에는 backend·bucket·version·checksum을
  기록한다. 어느 위키 노드가 업로드했든 다른 노드가 같은 객체를 읽을 수 있다. 기존 `LOCAL` 행은
  레거시 볼륨에서 계속 읽으며, 스페이스 삭제 시 revision·첨부 메타데이터와 실제 객체를 함께 정리한다.
- 에디터 선업로드는 `PENDING`으로 저장한 뒤 페이지 본문 저장 후 확정한다. 저장 전에 이탈한 객체는
  스케줄러가 최신 본문 참조를 대조해 확정하거나 보존기간 뒤 제거한다.
- 공동 편집 WebSocket에는 Access Token을 query로 보내지 않는다. 기존 JWT로 EDIT 권한을 확인해
  60초 opaque ticket을 발급하고, Redis에는 원문이 아닌 SHA-256 key와 v2 payload만 TTL로 저장한다.
  collaboration service는 `GETDEL`로 ticket을 원자적으로 한 번만 소비한다. payload 계약은
  `schema/collaboration-ticket-v2.schema.json`이 정본이다(v1에 발급 시점 `pageVersion`과 초안
  `draftEpoch`(reset_epoch, 행 없으면 0)를 더함 — 응답에도 두 값이 실린다). v1 스키마는 배포 전환기 호환 참고용으로 남긴다.

### 권한 거부 응답 계약

| 상황 | 상태 | 본문 |
|---|---|---|
| grant 없음 · 사유 불명 | `403` | `{"error":"VIEW 권한이 필요합니다 (space N)"}` (호출부 문구) |
| `denied_reason=PENDING` | `403` | `{"error":"승인 대기 중인 계정입니다"}` |
| `denied_reason=SUSPENDED` | `403` | `{"error":"정지된 계정입니다"}` |
| `denied_reason=DEACTIVATED` | `403` | `{"error":"비활성된 계정입니다"}` |
| org-service 불능(`UNAVAILABLE`·`DEADLINE_EXCEEDED`) | `503` | `{"error":"권한 서비스에 연결할 수 없습니다"}` |

`denied_reason`(common-proto 0.16.0)은 **거부 사유이지 장애 신호가 아니다** — 모르는 값은 일반 거부로
다룬다(값은 앞으로 늘 수 있다). 장애는 gRPC 상태 코드로만 판단하며 `503`이다. 프론트가 이 `503`을
"권한 없음"으로 그리면 org가 죽은 동안 사용자에게 "당신은 권한이 없다"고 거짓말하게 된다.
문구는 alm-backend와 같은 문자열이다(`PermissionDecision.accountMessage`가 두 서비스에서 한 벌씩
같은 값을 낸다) — 같은 org 상태를 서비스마다 다르게 말하면 사용자가 다른 조치를 하게 된다.

계정 상태가 아닌 거부는 각 호출부의 기존 문구를 그대로 낸다: 스페이스 가드는
`ACTION 권한이 필요합니다 (space N)`, 감사 로그는 `감사 로그는 스페이스 관리자만 볼 수 있습니다`,
남의 코멘트 삭제는 `본인의 코멘트만 삭제할 수 있습니다`.

**전역 관리자 판정은 org `CheckPermission(GLOBAL, ADMIN)` 하나다**(`GlobalAdminGuard`, 2026-09-12 —
alm-backend와 같은 판정). 관리자 현황(`/api/wiki/admin/stats`)과 스페이스 삭제 기록
(`/api/wiki/audit/space-deletions`)이 그 경로이고, 전 스페이스가 보이는 것
(`accessibleSpaces().all()` — 목록·검색 필터 전용)은 전역 관리자라는 뜻이 **아니다**. 그래서 승인 대기·정지된
계정도 위 표의 문구를 받는다(옛 grant 목록 판정에는 사유가 없어 전부 "전역 관리자만 볼 수 있습니다"였다).

판정은 30초 캐시된다(`GrpcPermissionClient`). grant 회수뿐 아니라 **계정 정지·비활성도 그만큼 늦게**
반영된다.

### 계정 상태 격리

권한 판정은 스페이스를 건드리는 경로만 지킨다 — 즐겨찾기·최근 문서·알림처럼 스페이스 grant를 묻지
않는 사용자 범위 읽기는 org REST가 막아 둔 승인 대기 계정에게도 열려 있었다. `AccountStatusInterceptor`가
`/api/wiki/**` 전체에서 요청자의 org 계정 상태를 확인하고 `PENDING`·`SUSPENDED`·`DEACTIVATED`면 위 표와
같은 문구로 403을 낸다. 상태는 `GetMembers([me])`로 읽고 30초 캐시한다(그만큼 반영이 늦다).
**org에 아직 그 사람이 없으면 통과**시킨다 — member 행은 첫 org 호출 때 생기고 위키가 먼저 불릴 수 있어서,
없는 것을 막으면 정상 사용자가 미러링 순서에 따라 무작위로 차단된다(org gRPC의 규칙과 같다).
org 불능은 `503`이고, 그 밖의 조회 실패는 warn만 남기고 통과시킨다(org 버그를 "계정 정지"로 말하지 않는다 —
권한이 필요한 경로는 그때도 fail-closed로 닫힌다).

게이트에서 빠지는 경로는 셋이다. `/actuator/**`(헬스체크를 org에 묶으면 org가 죽을 때 위키도 죽은 것으로
보고된다), `/internal/**`(호출자가 잡 워커라 JWT 주체가 없다), `/graphql`·`/v3/api-docs`(사용자 계정
격리의 대상이 아니다). `docs` 프로필에는 이 게이트 자체가 없다 — 거기에는 org 채널도 로그인도 없다.

### 사람 원장은 org-service다

위키는 사람에 대해 **id만** 저장한다. 이름·이메일·계정 상태는 org-service가 원장이고
`GetMembers(ids)`(common-proto 0.16.0)로 읽는다. 한 요청의 id 상한이 200이라 그 단위로 끊어 보내고,
묶음 하나라도 실패하면 결과 전체를 실패로 표시한다 — 부분 성공을 성공으로 읽으면 빠진 사람이
"없는 사람"이 되고, 계정 상태 게이트에서 그 오해는 정지된 계정을 통과시키는 것과 같다.

**알림 메일 발송기도 org-service다.** 위키는 SMTP를 직접 말하지 않고 허브의 내부 API에 제목과 본문을
넘긴다 — `POST /internal/org/mail`(`{to[], subject, text, source:"wiki"}` → 202 `{accepted, disabled}`),
`GET /internal/org/mail/status`(→ `{enabled}`, 60초 캐시). 인증은 사용자 JWT가 아니라 공유 비밀
`X-Internal-Token`(`ORG_INTERNAL_TOKEN`)이고, 타임아웃은 연결 2초·읽기 5초다. 한 요청의 수신자는
100명까지라 넘으면 그 크기로 나눠 보낸다 — 잘라내면 101번째 사람만 조용히 알림을 못 받는다. SMTP 서버·자격증명·TLS·
보내는 주소는 org의 관리 화면이 플랫폼 전체를 하나로 정하고, 재시도와 발송 로그(outbox)도 거기 있다.
서비스마다 `WIKI_MAIL_*`·`ALM_MAIL_*`로 갈라져 있던 설정이 한 곳으로 모인 결과다.

허브가 꺼져 있거나(`disabled`) `ORG_INTERNAL_TOKEN`이 비면 아무것도 나가지 않고 알림함만 남는다 —
설정 화면은 응답의 `emailConfigured`로 그 사실을 먼저 알린다. 발송 실패는 warn 로그로만 남는다.
**허브 상태는 요청 스레드에서 묻지 않는다**: 확인하려고 남의 서비스에 HTTP를 걸면 편집자의 저장이
그 왕복에 묶인다. 판단은 커밋 뒤 `wiki-mail` 스레드가 한다.

**알림 메일 주소**는 원장이 정본이고 개인 설정에 남은 주소는 폴백이다. 예전에는 스냅샷만 봐서,
org에서 이메일을 바꾸면 그 사람이 다시 다녀갈 때까지 옛 주소로 계속 보냈다. 지금은 커밋 뒤 발송
직전에 원장을 읽는다.

| 원장이 답한 것 | 보내는 주소 |
|---|---|
| 주소가 있다 | 원장의 주소 |
| 사람은 있는데 주소가 없다 | 개인 설정의 스냅샷 |
| `DEACTIVATED` · `SUSPENDED` | **보내지 않는다**(스냅샷으로 폴백하지 않는다) |
| 못 읽었다(org 불능·오류) | 개인 설정의 스냅샷 |
| 스냅샷도 없다 | 보내지 않는다(warn 로그) |

정지 계정을 빼는 것은 **위키가 alm-backend보다 한 가지 더 보는 것**이다. 메일 제목에 문서 제목이
그대로 실리는데(`'배포 절차' 문서가 …`), 정지된 계정은 계정 상태 게이트에 막혀 그 문서를 열 수도
없다. ALM은 비활성만 뺀다 — 두 서비스를 맞출지는 결정 대기다.

조회는 **한 트랜잭션에 한 번**이다. 그 트랜잭션에서 생긴 알림을 커밋까지 모아 두었다가 수신자 전원의
주소를 한 번에 읽는다(워처가 열 명인 문서를 고쳐도 왕복은 한 번). org 불능이 메일을 멈추지는 않는다 —
메일은 알림함의 사본이지 원본이 아니다.

**이름 폴백 보강**: 저장된 이름 스냅샷이 없는 자리(V28 이전 리비전, 토큰에 `name`이 없던 요청으로
만들어진 댓글, 협업 presence)는 응답을 만들 때 원장에서 채운다 — **응답 하나에 조회 한 번**이고,
못 읽으면 쓰던 폴백(`사용자 #7`)이 그대로 남는다. **남아 있는 스냅샷은 덮지 않는다**: 저장된 이름은
"그때 그 사람이 이 이름이었다"는 기록이라 지금 이름으로 바꾸면 옛 문서의 서명이 조용히 달라진다.
감사 로그는 보강하지 않는다 — 기록은 그 시점의 값 그대로여야 한다.

## 공개 문서 인스턴스(docs 프로필)

같은 이미지를 `SPRING_PROFILES_ACTIVE=docker,docs`로 한 번 더 띄우면 **로그인 없이 읽기만 되는**
두 번째 인스턴스가 된다(별도 `docsdb`). 팀 위키와 프로세스·DB·이벤트가 전부 분리된다.

- 인증 없음 — `DocsSecurityConfig`가 `SecurityConfig`를 대체하고, `DocsPrincipalFilter`가 모든
  요청에 합성 주체를 심는다(익명 `sub=0`, 임포터 `sub=1`). 컨트롤러가 예외 없이
  `jwt.getSubject()`를 파싱하기 때문이다. `sub=0`은 org-service에 없는 ID다.
- 경로 인가는 기본 거부다: `OPTIONS` · `GET /api/wiki/**` · `POST /graphql`만 열고,
  `X-Docs-Import-Token`이 맞은 요청에만 `/api/wiki/**` 쓰기를 연다. 나머지는 403
  (`{"error": "읽기 전용 문서 인스턴스입니다."}`). 조회수 기록은 임포터에게도 닫혀 있다.
- 사용자 범위·전역 관리자 경로는 GET이어도 그 앞에서 닫는다(`/notifications`, `/stars`,
  `/recent`, `/tasks`, `/audit/**`, `/admin/**`). 이 인스턴스에는 전역 관리자가 없지만
  (`PublicReadPermissionClient`가 전역 판정을 항상 거부한다) 인가를 서비스 계층 하나에만
  맡기지 않는다 — 경로에서도 닫는다. 하위 세그먼트 없는 `/api/wiki/audit`도 같은 규칙에
  걸린다(`DocsSecurityTest`가 못 박는다).
- 권한 판정은 org-service를 부르지 않는다 — `PublicReadPermissionClient`가 VIEW를 항상 허용하고
  그 위 등급은 임포터에게만 준다. gRPC 채널·Eureka·색인 gRPC·이벤트 발행·스케줄러 5종은 꺼진다.
- `DOCS_IMPORT_TOKEN`이 비어 있으면 임포트 경로도 닫혀 어떤 경로로도 쓰기가 되지 않는다.
- 이 인스턴스의 호스트 포트는 루프백에만 연다(임포터 전용). 웹 노출은 nginx `/api/docs/`가 맡고
  거기서 `X-Docs-Import-Token` 헤더를 제거한다.

## 이관(마이그레이션)은 이 서비스에 없다

Confluence Data Center·Notion에서 문서를 가져오는 엔진은 **migration-service**에 있다(W29 X4).
Document IR 스키마·정규화기·DC 클라이언트·잡 워커·보고서·`/api/migration/**` REST와 그 운영
가이드가 전부 그쪽 리포와 README로 옮겨 갔다. 위키에 남은 것은 "옮겨온 데이터를 원본 그대로 받아
넣는" 내부 쓰기 표면 하나뿐이다 — 위의 [내부 이관 API](#내부-이관-api-internalwikiimport-w29-x1).

가른 이유는 경계다. 이관은 남의 서버 사정(인증·속도 제한·버전)에 끌려다니는 장기 실행 잡이고,
위키는 그 사정을 몰라야 한다. 엔진이 위키 안에 있으면 DC 한 곳의 응답 지연이 위키 배포 주기와
스키마에 묶인다.

- 잡 원장 테이블(`migration_*`)은 V37에서 지웠다. 위키가 갱신하지 않는 원장을 들고 있으면
  엔진 쪽 원장과 갈라진 사본이 된다.
- `page.imported_author_name` / `imported_source_url`은 남는다. 잡 원장이 아니라 문서 자신의
  속성이고("원본 작성자를 우리 계정에서 못 찾았다"), import API가 지금도 채운다.
- 관리 화면은 wiki-front `/admin/migrations`(전역 관리자)에 그대로 있고, 호출 대상만
  `/api/migration/**`으로 바뀌었다.

## 환경 변수

| 변수 | 기본값 | 용도 |
|---|---|---|
| `WIKI_DB_URL` | `jdbc:postgresql://localhost:5433/wikidb` | PostgreSQL 연결 |
| `WIKI_DB_USERNAME` / `WIKI_DB_PASSWORD` | `keycloak` / `keycloak` | DB 자격증명 |
| `AUTH_JWKS_URI` | `http://localhost:9000/.well-known/jwks.json` | JWT 공개키 |
| `PLATFORM_ISSUER` / `PLATFORM_AUDIENCE` | `http://localhost:9000` / `platform-api` | JWT 검증 계약 |
| `ORG_GRPC_HOST` / `ORG_GRPC_PORT` | `localhost` / `9131` | SPACE 권한 판정·계정 상태 조회 |
| `ORG_GRPC_DEADLINE_SECONDS` | `5` | org gRPC 호출 데드라인(콜드 스타트 흡수) |
| `ORG_INTERNAL_URI` | `http://localhost:9130` | 플랫폼 메일 허브(org-service) 내부 API 주소 |
| `ORG_INTERNAL_TOKEN` | 빈 값 | 허브 내부 API 공유 비밀(`X-Internal-Token`). 비면 메일 채널 자체가 꺼진다 |
| `WIKI_PUBLIC_URL` | `http://localhost/wiki` | 알림 메일 본문의 링크가 가리킬 위키 주소(브라우저 기준) |
| `WIKI_MAIL_DIGEST_ENABLED` | `true` | "하루 한 번 요약" 시계 on/off |
| `WIKI_MAIL_DIGEST_CRON` | `0 0 9 * * *` | 요약 발송 시각(서버 시간, cron 6자리). 인스턴스 하나만 켜 둔다 |
| `WIKI_GRPC_ENABLED` / `WIKI_GRPC_PORT` | `true` / `9111` | 콘텐츠 조달 gRPC |
| `WIKI_GRPC_BIND_ADDRESS` | `0.0.0.0` | gRPC 바인드 주소. 컨테이너 격리가 없는 호스트 실행은 `127.0.0.1` |
| `SEARCH_MODE` | 빈 값 | 플랫폼 검색 설치 옵션. `lite`면 gRPC 서버를 띄우지 않는다(빈 값이면 예전처럼 켬) |
| `REDIS_HOST` / `REDIS_PORT` | `localhost` / `6379` | 이벤트 스트림 |
| `PLATFORM_EVENTS_ENABLED` | `true` | 이벤트 발행 on/off(`platform.events.enabled`) |
| `WIKI_STORAGE_WRITE_BACKEND` | `local` | 신규 첨부 저장소(`local` / `s3`) |
| `WIKI_S3_ENABLED` / `WIKI_S3_BUCKET` | `false` / `wiki-attachments` | S3 저장소 활성화·버킷 |
| `WIKI_S3_REGION` / `WIKI_S3_ENDPOINT` | `ap-northeast-2` / 빈 값 | S3 리전·호환 endpoint |
| `WIKI_S3_PATH_STYLE_ACCESS` | `false` | S3Mock·일부 호환 저장소 path-style |
| `WIKI_S3_ACCESS_KEY` / `WIKI_S3_SECRET_KEY` | 빈 값 | S3 요청 서명 자격증명 |
| `WIKI_FILES_DIR` | `./data/attachments` | 기존 LOCAL 첨부 읽기 경로 |
| `WIKI_MAX_ATTACHMENT_MB` | `20` | 파일·요청 최대 크기(MB) |
| `WIKI_MD_IMPORT_ZIP_MAX_ENTRIES` | `1000` | Markdown zip 가져오기 — 항목 수 상한 |
| `WIKI_MD_IMPORT_ZIP_MAX_TOTAL_SIZE` | `200MB` | Markdown zip 가져오기 — 실제로 풀린 크기 합계 상한(압축 폭탄 방어) |
| `WIKI_MD_IMPORT_ZIP_MAX_ENTRY_SIZE` | `20MB` | Markdown zip 가져오기 — 첨부로 올릴 항목 하나의 상한(.md는 1MB 고정) |
| `WIKI_MD_IMPORT_ZIP_MAX_PAGES` | `300` | Markdown zip 가져오기 — 한 번에 만드는 문서·폴더 수 상한 |
| `WIKI_PENDING_ATTACHMENT_RETENTION` | `PT24H` | PENDING 첨부 정리 유예 |
| `WIKI_COLLABORATION_TICKET_TTL` | `PT1M` | WebSocket 접속용 1회 ticket TTL(최대 5분) |
| `EUREKA_URI` | `http://localhost:8761/eureka` | 로컬 서비스 등록 |
| `WIKI_EUREKA_ENABLED` | `true`(docker) | Compose 다중 노드 REST 로드밸런싱 등록 |
| `DOCS_IMPORT_TOKEN` | 빈 값 | docs 프로필 임포터 토큰. 비면 쓰기 경로 전면 차단 |
| `WIKI_INTERNAL_TOKEN` | 빈 값 | 내부 이관 API(`/internal/wiki/import`) 공유 비밀. 비면 그 경로 전면 차단 |
| `WIKI_IMPORT_MAX_ATTACHMENT_BYTES` | `53687091200`(50GiB) | 이관 경로 전용 첨부 상한(`WIKI_MAX_ATTACHMENT_MB`와 무관) |
| `WIKI_IMPORT_RAW_MAX_BYTES` / `WIKI_IMPORT_PART_SIZE_BYTES` | `16777216` / `16777216` | 이관 raw 단일 요청 상한 / 업로드 세션 기본 파트 크기 |
| `WIKI_IMPORT_UPLOAD_SESSION_TTL` | `PT72H` | 미완료 업로드 세션 TTL(마지막 파트 기준) — 지나면 저장소 multipart Abort |
| `WIKI_IMPORT_UPLOAD_JANITOR_ENABLED` / `_INTERVAL` / `WIKI_IMPORT_UPLOAD_STALE_VERIFYING` | `true` / `PT15M` / `PT30M` | 업로드 세션 정리 작업 |
| `WIKI_IMPORT_UPLOAD_VERIFY_THREADS` | `2` | 업로드 재검증(저장 객체 재읽기) 풀 |
| `WIKI_IMPORT_MAX_CONCURRENT` / `WIKI_IMPORT_RETRY_AFTER_SECONDS` | `16` / `2` | import 벌크헤드 — 초과 시 429 + Retry-After |
| `WIKI_IMPORT_UPLOAD_MODE` / `WIKI_IMPORT_PRESIGN_TTL` | `auto` / `PT15M` | 이관 업로드 모드 — auto: S3면 presign 왕복 프로브 성공 시 presigned(바이트가 위키를 지나지 않음), 아니면 proxy로 강등. presigned URL 만료 |
| `WIKI_S3_PRESIGN_ENDPOINT` | 빈 값(=`WIKI_S3_ENDPOINT`) | presigned URL 서명 endpoint — 이관 엔진이 닿는 주소 |
| `WIKI_S3_EMULATOR` | 빈 값(추정) | s3mock 같은 에뮬레이터인가(`storage-info.emulator`). 비면 endpoint에 `s3mock`이 있는지로 추정 |

## 테스트와 배포

```powershell
.\gradlew.bat test      # REST·권한·revision·gRPC·이벤트 + PostgreSQL(Testcontainers) 스키마·쓰기 경로
.\gradlew.bat bootJar   # build/libs/app.jar
docker build -t wiki-backend .
```

대부분의 테스트는 H2(`create-drop`, 마이그레이션 미적용)로 빠르게 돈다. 실제 스키마(CHECK·FK·네이티브 질의)는
`PostgresTestSupport`를 상속한 클래스(`schema/PostgresWritePathTest`·`PostgresPurgeTest`)와
`FlywaySchemaValidationTest`가 PostgreSQL 16 + Flyway + `ddl-auto=validate`로 검증한다. 이들과 S3 다중 노드
저장소 통합 테스트는 Testcontainers를 사용하므로 Docker가 필요하다(CI ubuntu 러너에는 있다). `Dockerfile`은 런타임 전용이며 먼저 `bootJar`를 실행해야 한다. Compose에서는
각 위키 인스턴스가 Eureka에 등록되고 gateway-server의 `lb://wiki-backend`가 REST 요청을 분산한다.

## 디렉터리 구조

도메인별 수직 분할(package-by-feature)이다. 리포 규약은 [CLAUDE.md](CLAUDE.md).

```text
src/main/java/com/platform/wikibackend/
├─ space/         스페이스 REST·서비스·DTO
├─ page/          페이지 생명주기(PageService)·복사·이동·메타·이력(RevisionService)·트리·휴지통·보관·블로그
├─ attachment/    첨부 REST·LOCAL/S3 저장소·PENDING 수명주기·버전
├─ comment/ reaction/ label/ watch/ task/ template/ personal/  협업 부가 기능
├─ notification/  알림함·즉시/요약 메일(org 메일 허브 경유)
├─ search/        라이트 검색(GraphQL, OpenSearch 없는 배포)
├─ export/        PDF·Word(.docx) 내보내기(외부 URL을 열지 않는다, 범위·권한 판정은 ExportDocuments 공용)
├─ mdimport/      Markdown 파일·zip 가져오기(사용자 업로드 → PageService.create + 첨부, 이관 엔진 아님)
├─ collaboration/ 단기 WebSocket ticket 발급·Redis v2 계약·공동 초안 리셋
├─ importapi/     이관 엔진이 부르는 내부 쓰기 API(/internal/wiki/import)
├─ permission/    effective 판정(제한·초안)·org-service gRPC 어댑터(판정·팀·제한 주체)
├─ directory/     org-service 사용자 원장 어댑터(GetMembers — 주소·이름·상태)
├─ grpc/          search-service용 WikiContentService
├─ event/         커밋 이후 Redis Streams 발행
├─ audit/ admin/  감사 로그·관리자 통계
├─ domain/        엔티티
├─ repository/    JPA 저장소(PageSearchRepository = 라이트 검색 질의)
├─ security/      계정 상태 게이트(/api/wiki/** 인터셉터)
├─ config/        보안 체인·내부 토큰·OpenAPI·docs 프로필
└─ common/        예외 핸들러·공통 유틸
```
