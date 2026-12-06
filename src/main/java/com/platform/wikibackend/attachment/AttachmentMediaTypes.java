package com.platform.wikibackend.attachment;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Set;

final class AttachmentMediaTypes {

    static final String OCTET_STREAM = "application/octet-stream";
    /**
     * 판정에 보는 앞부분 바이트 수. WebM은 EBML 헤더 안의 DocType("webm")이 보통 24~40바이트 사이에 있어
     * 예전 16바이트로는 Matroska와 구분하지 못한다. 스트림을 미리 읽는 호출부(이관 스테이징·업로드 세션)도
     * 이 값만큼 읽는다 — 덜 주면 octet-stream(다운로드 전용)으로 떨어질 뿐 잘못 열리지는 않는다.
     */
    static final int SNIFF_BYTES = 64;
    /*
     * 인라인으로 내보내도 되는 타입.
     *
     * SVG·HTML은 브라우저가 문서로 실행하므로 절대 넣지 않는다(스크립트가 우리 오리진에서 돈다).
     * PDF는 넣는다 — 브라우저 내장 뷰어가 자체 샌드박스에서 열고 DOM에 닿지 못하며, 첨부 미리보기가
     * 필요한 문서의 대부분이 PDF다. 응답에는 nosniff와 same-origin CORP를 함께 건다(컨트롤러).
     *
     * 동영상·오디오(N9)는 브라우저 미디어 파이프라인이 디코딩만 하고 스크립트를 돌리지 않는다. 주소창으로 직접
     * 열려도 미디어 뷰어 문서가 되며, 응답의 CSP sandbox가 그 문서의 오리진 권한을 뺏는다. audio/webm은 스니퍼가
     * 내지 않지만(컨테이너만으로 오디오 전용 WebM을 가릴 수 없어 video/webm으로 저장) 같은 안전성이라 목록에 둔다.
     */
    private static final Set<String> SAFE_INLINE = Set.of(
            "image/png", "image/jpeg", "image/gif", "image/webp", "application/pdf",
            "video/mp4", "video/webm",
            "audio/mpeg", "audio/ogg", "audio/wav", "audio/mp4", "audio/webm");

    /** MP4(ISO BMFF) 중 오디오 전용 브랜드. */
    private static final Set<String> MP4_AUDIO_BRANDS = Set.of("M4A ", "M4B ", "M4P ", "F4A ", "F4B ");
    /**
     * MP4로 인정하는 영상 브랜드. 같은 ftyp 컨테이너를 HEIC·AVIF(이미지)·QuickTime·3GP도 쓰므로 허용 목록으로 고른다.
     */
    private static final Set<String> MP4_VIDEO_BRANDS = Set.of(
            "isom", "iso2", "iso3", "iso4", "iso5", "iso6", "iso7", "iso8", "iso9",
            "mp41", "mp42", "mp71", "avc1", "dash", "M4V ", "M4VH", "M4VP", "MSNV", "mmp4", "f4v ");

    private AttachmentMediaTypes() {
    }

    static String detect(InputStream input) throws IOException {
        byte[] header = input.readNBytes(SNIFF_BYTES);
        if (startsWith(header, new byte[]{(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a})) {
            return "image/png";
        }
        if (startsWith(header, new byte[]{(byte) 0xff, (byte) 0xd8, (byte) 0xff})) {
            return "image/jpeg";
        }
        if (startsWith(header, ascii("GIF87a")) || startsWith(header, ascii("GIF89a"))) {
            return "image/gif";
        }
        if (header.length >= 12
                && Arrays.equals(Arrays.copyOfRange(header, 0, 4), ascii("RIFF"))
                && Arrays.equals(Arrays.copyOfRange(header, 8, 12), ascii("WEBP"))) {
            return "image/webp";
        }
        if (startsWith(header, ascii("%PDF-"))) {
            return "application/pdf";
        }
        if (header.length >= 12
                && Arrays.equals(Arrays.copyOfRange(header, 0, 4), ascii("RIFF"))
                && Arrays.equals(Arrays.copyOfRange(header, 8, 12), ascii("WAVE"))) {
            return "audio/wav";
        }
        if (header.length >= 12 && Arrays.equals(Arrays.copyOfRange(header, 4, 8), ascii("ftyp"))) {
            String brand = new String(header, 8, 4, StandardCharsets.US_ASCII);
            if (MP4_AUDIO_BRANDS.contains(brand)) return "audio/mp4";
            if (MP4_VIDEO_BRANDS.contains(brand)) return "video/mp4";
            return OCTET_STREAM;
        }
        if (startsWith(header, new byte[]{0x1a, 0x45, (byte) 0xdf, (byte) 0xa3})) {
            return isWebm(header) ? "video/webm" : OCTET_STREAM;
        }
        if (startsWith(header, ascii("OggS"))) {
            return "audio/ogg";
        }
        if (startsWith(header, ascii("ID3")) || isMp3Frame(header)) {
            return "audio/mpeg";
        }
        return OCTET_STREAM;
    }

    static boolean isSafeInline(String contentType) {
        return contentType != null && SAFE_INLINE.contains(contentType);
    }

    /** EBML 헤더 안의 DocType 요소(ID 0x4282, 1바이트 길이 0x84) 값이 "webm"인가. Matroska(mkv)는 거른다. */
    private static boolean isWebm(byte[] header) {
        byte[] webm = ascii("webm");
        for (int i = 4; i + 3 + webm.length <= header.length; i++) {
            if (header[i] == 0x42 && header[i + 1] == (byte) 0x82 && header[i + 2] == (byte) 0x84) {
                return Arrays.equals(Arrays.copyOfRange(header, i + 3, i + 3 + webm.length), webm);
            }
        }
        return false;
    }

    /**
     * ID3 태그 없는 MP3 — MPEG 프레임 동기(11비트 1) + 레이어 III + 예약 아닌 버전·비트레이트·샘플레이트.
     * 레이어 비트 00인 AAC ADTS(FF F1/F9)는 audio/aac라 여기서 빠진다.
     */
    private static boolean isMp3Frame(byte[] h) {
        if (h.length < 4) return false;
        int b1 = h[1] & 0xff;
        int b2 = h[2] & 0xff;
        if ((h[0] & 0xff) != 0xff || (b1 & 0xe0) != 0xe0) return false;
        if (((b1 >> 3) & 0x03) == 0x01) return false;   // 예약 버전
        if (((b1 >> 1) & 0x03) != 0x01) return false;   // 레이어 III만
        int bitrate = (b2 >> 4) & 0x0f;
        int sampleRate = (b2 >> 2) & 0x03;
        return bitrate != 0x0f && bitrate != 0 && sampleRate != 0x03;
    }

    private static boolean startsWith(byte[] bytes, byte[] prefix) {
        if (bytes.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) {
            if (bytes[i] != prefix[i]) return false;
        }
        return true;
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }
}
