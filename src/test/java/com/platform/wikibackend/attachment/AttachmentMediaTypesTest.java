package com.platform.wikibackend.attachment;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 형식 판정은 바이트(시그니처)로만 한다 — 브라우저가 보낸 MIME·확장자는 믿지 않는다.
 * 동영상·오디오(N9)는 컨테이너 시그니처로 판정하고, 같은 컨테이너를 쓰는 이미지(HEIC·AVIF)나
 * 허용하지 않는 변종(QuickTime·Matroska·AAC ADTS)은 octet-stream으로 떨어져 다운로드 전용이 된다.
 */
class AttachmentMediaTypesTest {

    static byte[] mp4(String brand) {
        return concat(new byte[]{0, 0, 0, 0x20}, ascii("ftyp"), ascii(brand), new byte[]{0, 0, 2, 0},
                ascii("isomiso2avc1mp41"));
    }

    /** EBML 헤더 + DocType 요소(0x4282, 길이 4) — 실제 인코더 출력 배치. */
    static byte[] ebml(String docType) {
        return concat(new byte[]{0x1a, 0x45, (byte) 0xdf, (byte) 0xa3, (byte) 0x9f,
                        0x42, (byte) 0x86, (byte) 0x81, 0x01,
                        0x42, (byte) 0xf7, (byte) 0x81, 0x01,
                        0x42, (byte) 0xf2, (byte) 0x81, 0x04,
                        0x42, (byte) 0xf3, (byte) 0x81, 0x08,
                        0x42, (byte) 0x82, (byte) (0x80 | docType.length())},
                ascii(docType), new byte[]{0x42, (byte) 0x87, (byte) 0x81, 0x04});
    }

    static byte[] wav() {
        return concat(ascii("RIFF"), new byte[]{0x24, 0, 0, 0}, ascii("WAVEfmt "), new byte[16]);
    }

    @Test
    void 동영상_오디오_컨테이너를_시그니처로_판정한다() throws IOException {
        assertThat(detect(mp4("isom"))).isEqualTo("video/mp4");
        assertThat(detect(mp4("mp42"))).isEqualTo("video/mp4");
        assertThat(detect(mp4("M4V "))).isEqualTo("video/mp4");
        assertThat(detect(mp4("M4A "))).isEqualTo("audio/mp4");
        assertThat(detect(ebml("webm"))).isEqualTo("video/webm");
        assertThat(detect(concat(ascii("ID3"), new byte[]{4, 0, 0, 0, 0, 0, 0x21}))).isEqualTo("audio/mpeg");
        // ID3 태그 없는 MP3 — MPEG-1 Layer III 프레임 동기
        assertThat(detect(new byte[]{(byte) 0xff, (byte) 0xfb, (byte) 0x90, 0x64, 0, 0, 0, 0})).isEqualTo("audio/mpeg");
        assertThat(detect(concat(ascii("OggS"), new byte[]{0, 2, 0, 0, 0, 0, 0, 0}))).isEqualTo("audio/ogg");
        assertThat(detect(wav())).isEqualTo("audio/wav");
    }

    @Test
    void 같은_컨테이너의_이미지나_허용하지_않는_변종은_octet_stream이다() throws IOException {
        assertThat(detect(mp4("heic"))).isEqualTo("application/octet-stream");   // HEIF 이미지
        assertThat(detect(mp4("avif"))).isEqualTo("application/octet-stream");
        assertThat(detect(mp4("qt  "))).isEqualTo("application/octet-stream");   // QuickTime MOV
        assertThat(detect(ebml("matroska"))).isEqualTo("application/octet-stream");
        // AAC ADTS(레이어 비트 00)는 MP3가 아니다
        assertThat(detect(new byte[]{(byte) 0xff, (byte) 0xf1, 0x50, (byte) 0x80, 0, 0, 0, 0}))
                .isEqualTo("application/octet-stream");
        // DocType이 앞 16바이트 밖에 있어도 판정에는 앞 SNIFF_BYTES를 본다 — 16바이트만 주면 모른다(안전 쪽)
        byte[] webm = ebml("webm");
        assertThat(detect(java.util.Arrays.copyOf(webm, 16))).isEqualTo("application/octet-stream");
        assertThat(AttachmentMediaTypes.SNIFF_BYTES).isGreaterThanOrEqualTo(webm.length);
    }

    @Test
    void 기존_이미지_PDF_판정은_그대로다() throws IOException {
        assertThat(detect(new byte[]{(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a})).isEqualTo("image/png");
        assertThat(detect(concat(ascii("RIFF"), new byte[4], ascii("WEBPVP8 ")))).isEqualTo("image/webp");
        assertThat(detect(ascii("%PDF-1.7\n"))).isEqualTo("application/pdf");
        assertThat(detect(ascii("<svg xmlns=\"http://www.w3.org/2000/svg\">"))).isEqualTo("application/octet-stream");
    }

    @Test
    void 인라인_허용_목록() {
        for (String t : new String[]{"image/png", "image/jpeg", "image/gif", "image/webp", "application/pdf",
                "video/mp4", "video/webm", "audio/mpeg", "audio/ogg", "audio/wav", "audio/mp4", "audio/webm"}) {
            assertThat(AttachmentMediaTypes.isSafeInline(t)).as(t).isTrue();
        }
        for (String t : new String[]{"image/svg+xml", "text/html", "application/octet-stream",
                "video/quicktime", "video/x-matroska", "video/ogg", null}) {
            assertThat(AttachmentMediaTypes.isSafeInline(t)).as(String.valueOf(t)).isFalse();
        }
    }

    private static String detect(byte[] bytes) throws IOException {
        return AttachmentMediaTypes.detect(new ByteArrayInputStream(bytes));
    }

    static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.writeBytes(p);
        return out.toByteArray();
    }
}
